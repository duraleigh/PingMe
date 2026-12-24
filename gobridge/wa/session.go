// SPDX-License-Identifier: AGPL-3.0-or-later

package wa

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"sync"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/appstate"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waMmsRetry"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

// EventSink receives every event as one JSON object. Kotlin implements it. Calls come
// from whatsmeow's own goroutines and must return quickly.
type EventSink interface {
	OnEvent(json string)
}

// Errors Kotlin tells apart by the code before the colon.
var (
	ErrNotLoggedIn  = errors.New("NOT_LOGGED_IN: this phone number is not linked")
	ErrNotConnected = errors.New("NOT_CONNECTED: not connected to WhatsApp")
	ErrRejected     = errors.New("REJECTED: WhatsApp refused the request")
)

const requestTimeout = 60 * time.Second

// Session is one linked WhatsApp account: its device keys in a SQLite file, the live
// connection, and every request on it.
type Session struct {
	container *sqlstore.Container
	device    *store.Device
	client    *whatsmeow.Client
	sink      EventSink
	log       zerolog.Logger

	mu    sync.Mutex
	names map[string]string
	// Downloads waiting for the phone to upload an expired file again, by message id.
	retries map[string]chan *events.MediaRetry
	// The phone's own key for a chat PingMe knows by its canonical id, for history requests.
	historyKeys map[string]string
	// When the hidden ids of the phone-number contacts were last asked for.
	hiddenIDsAskedAt time.Time
	// Coalesces a burst of contact changes into one "contacts" event.
	contactsTimer *time.Timer
}

// retryWait is how long a download waits for the phone to upload an expired file again.
const retryWait = 45 * time.Second

// NewSession opens (or creates) the device store at dbPath. A fresh store is not linked
// yet: PairCode links it; IsLoggedIn says which.
func NewSession(dbPath string, sink EventSink) (*Session, error) {
	ctx := context.Background()
	container, err := sqlstore.New(ctx, "sqlite3", storeAddress(dbPath), waLogger("store"))
	if err != nil {
		return nil, fmt.Errorf("could not open the WhatsApp store: %w", err)
	}
	device, err := container.GetFirstDevice(ctx)
	if err != nil {
		_ = container.Close()
		return nil, fmt.Errorf("could not read the WhatsApp store: %w", err)
	}
	s := &Session{
		container:   container,
		device:      device,
		sink:        sink,
		log:         newLogger("whatsmeow"),
		names:       make(map[string]string),
		retries:     make(map[string]chan *events.MediaRetry),
		historyKeys: make(map[string]string),
	}
	s.client = whatsmeow.NewClient(device, waLogger("client"))
	s.client.EnableAutoReconnect = true
	s.client.AutomaticMessageRerequestFromPhone = true
	s.client.AddEventHandler(s.handleEvent)
	return s, nil
}

// IsLoggedIn is whether the store holds a linked device.
func (s *Session) IsLoggedIn() bool {
	return s.client.Store.ID != nil
}

// OwnID is the account's own user id (phone number form), or "" before linking.
func (s *Session) OwnID() string {
	if s.client.Store.ID == nil {
		return ""
	}
	return s.client.Store.ID.ToNonAD().String()
}

// OwnPhone is the account's phone number digits, or "" before linking.
func (s *Session) OwnPhone() string {
	if s.client.Store.ID == nil {
		return ""
	}
	return s.client.Store.ID.User
}

// OwnLID is the account's hidden id, which group messages may come from.
func (s *Session) OwnLID() string {
	if s.client.Store.LID.IsEmpty() {
		return ""
	}
	return s.client.Store.LID.ToNonAD().String()
}

// PushName is the name WhatsApp shows for this account.
func (s *Session) PushName() string {
	return s.client.Store.PushName
}

// Connect opens the connection. Before linking it connects anonymously so PairCode can run.
func (s *Session) Connect() error {
	if s.client.IsConnected() {
		return nil
	}
	return s.client.Connect()
}

// Disconnect closes the connection and stops the automatic reconnects.
func (s *Session) Disconnect() {
	s.client.Disconnect()
}

// Close disconnects and closes the store. The session is unusable afterwards.
func (s *Session) Close() {
	s.client.Disconnect()
	_ = s.container.Close()
}

// Logout unlinks this device from the account on WhatsApp's side and clears the store.
func (s *Session) Logout() error {
	ctx, cancel := s.ctx()
	defer cancel()
	return s.client.Logout(ctx)
}

// PairCode asks WhatsApp for the eight-character code the user types into WhatsApp on
// the phone (Linked devices > Link a device > Link with phone number instead). The
// number is international, digits only. Linking finishes with a "pairSuccess" event,
// after which the connection comes up as the linked device by itself.
func (s *Session) PairCode(phone string) (string, error) {
	if s.IsLoggedIn() {
		return "", fmt.Errorf("%w: already linked", ErrRejected)
	}
	if err := s.Connect(); err != nil {
		return "", err
	}
	ctx, cancel := s.ctx()
	defer cancel()
	code, err := s.client.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, "Chrome (Android)")
	if err != nil {
		return "", err
	}
	return code, nil
}

// ListGroups returns every joined group, communities included, as a JSON array of Chat.
func (s *Session) ListGroups() (string, error) {
	ctx, cancel := s.ctx()
	defer cancel()
	groups, err := s.client.GetJoinedGroups(ctx)
	if err != nil {
		return "", wrap(err)
	}
	chats := make([]Chat, 0, len(groups))
	for _, g := range groups {
		chats = append(chats, convertGroup(g, s.me(), s.nameOf))
	}
	return marshal(chats)
}

// GroupInfo returns one group as a Chat.
func (s *Session) GroupInfo(jid string) (string, error) {
	group, err := parseJID(jid)
	if err != nil {
		return "", err
	}
	ctx, cancel := s.ctx()
	defer cancel()
	info, err := s.client.GetGroupInfo(ctx, group)
	if err != nil {
		return "", wrap(err)
	}
	return marshal(convertGroup(info, s.me(), s.nameOf))
}

// Contacts returns everyone the phone's WhatsApp knows, as a JSON array of Participant.
func (s *Session) Contacts() (string, error) {
	ctx, cancel := s.ctx()
	defer cancel()
	all, err := s.client.Store.Contacts.GetAllContacts(ctx)
	if err != nil {
		return "", err
	}
	s.learnHiddenIDs(ctx, all)
	// One person per phone number: a contact WhatsApp also files under its hidden id is
	// folded into the phone-number entry, so the hidden id never shows (owner, Gate G7).
	byID := make(map[string]*Participant, len(all))
	order := make([]string, 0, len(all))
	for jid, info := range all {
		name := contactName(info)
		if name == "" {
			continue
		}
		p := Participant{ID: jid.ToNonAD().String(), Name: name}
		switch jid.Server {
		case types.DefaultUserServer:
			p.Phone = jid.User
		case types.HiddenUserServer:
			if phone := s.phoneOf(jid); phone != "" {
				p.ID = types.NewJID(phone, types.DefaultUserServer).String()
				p.Phone = phone
			}
		}
		if known := byID[p.ID]; known != nil {
			if known.Name == "" {
				known.Name = p.Name
			}
			continue
		}
		copy := p
		byID[p.ID] = &copy
		order = append(order, p.ID)
	}
	people := make([]Participant, 0, len(order))
	for _, id := range order {
		people = append(people, *byID[id])
	}
	return marshal(people)
}

// learnHiddenIDs asks WhatsApp, once per session, which hidden id each phone-number
// contact goes by, so the library's map between the two is filled before anything is
// filed by it (owner, Gate G7: a contact listed twice, replies under the hidden id). The
// library stores what the lookup returns; the lookups run in batches.
func (s *Session) learnHiddenIDs(ctx context.Context, all map[types.JID]types.ContactInfo) {
	// Any contact still unmapped is asked about again, but not more than every few minutes:
	// a contact who joins WhatsApp mid-session gets mapped on the next contacts refresh.
	s.mu.Lock()
	recent := time.Since(s.hiddenIDsAskedAt) < hiddenIDRetry
	if !recent {
		s.hiddenIDsAskedAt = time.Now()
	}
	s.mu.Unlock()
	if recent || !s.client.IsConnected() {
		return
	}
	numbers := make([]types.JID, 0, len(all))
	for jid := range all {
		if jid.Server == types.DefaultUserServer {
			if _, err := s.client.Store.LIDs.GetLIDForPN(ctx, jid.ToNonAD()); err == nil {
				continue // already known
			}
			numbers = append(numbers, jid.ToNonAD())
		}
	}
	for start := 0; start < len(numbers); start += hiddenIDBatch {
		end := min(start+hiddenIDBatch, len(numbers))
		if _, err := s.client.GetUserInfo(ctx, numbers[start:end]); err != nil {
			s.log.Warn().Err(err).Int("from", start).Msg("Could not learn hidden ids for contacts")
			return
		}
	}
	s.log.Info().Int("contacts", len(numbers)).Msg("Learned hidden ids for contacts")
}

const (
	hiddenIDBatch = 50
	hiddenIDRetry = 5 * time.Minute
)

// IDPair is a hidden id and the phone-number id it belongs to.
type IDPair struct {
	LID   string `json:"lid"`
	Phone string `json:"phone"`
}

// HiddenIDMap returns every hidden id the library can pair with a phone-number id, as a
// JSON array of IDPair, so chats an earlier build filed under a hidden id can be folded
// into the number's chat (owner, Gate G7).
func (s *Session) HiddenIDMap() (string, error) {
	ctx, cancel := s.ctx()
	defer cancel()
	all, err := s.client.Store.Contacts.GetAllContacts(ctx)
	if err != nil {
		return "", err
	}
	s.learnHiddenIDs(ctx, all)
	seen := map[string]bool{}
	pairs := []IDPair{}
	add := func(lid, pn types.JID) {
		if lid.IsEmpty() || pn.IsEmpty() || seen[lid.String()] {
			return
		}
		seen[lid.String()] = true
		pairs = append(pairs, IDPair{LID: lid.ToNonAD().String(), Phone: pn.ToNonAD().String()})
	}
	for jid := range all {
		switch jid.Server {
		case types.HiddenUserServer:
			if pn, err := s.client.Store.LIDs.GetPNForLID(ctx, jid.ToNonAD()); err == nil {
				add(jid, pn)
			}
		case types.DefaultUserServer:
			if lid, err := s.client.Store.LIDs.GetLIDForPN(ctx, jid.ToNonAD()); err == nil {
				add(lid, jid)
			}
		}
	}
	return marshal(pairs)
}

// ContactName is the name the phone's WhatsApp has for a user, or "".
func (s *Session) ContactName(jid string) string {
	user, err := parseJID(jid)
	if err != nil {
		return ""
	}
	return s.nameOf(user)
}

// PhoneOf resolves a hidden (LID) user id to a phone number, or "".
func (s *Session) PhoneOf(jid string) string {
	user, err := parseJID(jid)
	if err != nil {
		return ""
	}
	return s.phoneOf(user)
}

// SendText sends text, as a reply when replyJSON (a ReplyRequest) is not empty. Returns
// the Message as sent.
func (s *Session) SendText(chat, text, replyJSON string) (string, error) {
	to, err := parseJID(chat)
	if err != nil {
		return "", err
	}
	reply, err := parseReply(replyJSON)
	if err != nil {
		return "", err
	}
	msg := &waE2E.Message{}
	if reply == nil {
		msg.Conversation = proto.String(text)
	} else {
		msg.ExtendedTextMessage = &waE2E.ExtendedTextMessage{Text: proto.String(text), ContextInfo: s.contextFor(to, reply)}
	}
	return s.send(to, msg, Message{Kind: "text", Text: text, ReplyTo: quoteOf(reply)})
}

// SendMedia uploads a file and sends it. kind is "image", "video", "gif", "voice",
// "audio", "document", or "sticker"; voice notes go as push-to-talk audio.
func (s *Session) SendMedia(chat, path, mime, kind, fileName, caption string, seconds, width, height int64, replyJSON string) (string, error) {
	to, err := parseJID(chat)
	if err != nil {
		return "", err
	}
	reply, err := parseReply(replyJSON)
	if err != nil {
		return "", err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	mediaType := whatsmeow.MediaDocument
	switch kind {
	case "image", "sticker":
		mediaType = whatsmeow.MediaImage
	case "video", "gif":
		mediaType = whatsmeow.MediaVideo
	case "voice", "audio":
		mediaType = whatsmeow.MediaAudio
	}
	ctx, cancel := context.WithTimeout(s.log.WithContext(context.Background()), 5*time.Minute)
	defer cancel()
	up, err := s.client.Upload(ctx, data, mediaType)
	if err != nil {
		return "", wrap(err)
	}
	info := s.contextFor(to, reply)
	msg := &waE2E.Message{}
	media := &Media{Type: string(mediaType), Mime: mime, DirectPath: up.DirectPath, URL: up.URL, MediaKey: b64(up.MediaKey),
		FileSHA256: b64(up.FileSHA256), FileEncSHA256: b64(up.FileEncSHA256), FileLength: int64(up.FileLength),
		Width: width, Height: height, Seconds: seconds, FileName: fileName, Caption: caption}
	switch kind {
	case "image":
		msg.ImageMessage = &waE2E.ImageMessage{URL: &up.URL, DirectPath: &up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256,
			FileEncSHA256: up.FileEncSHA256, FileLength: &up.FileLength, Mimetype: &mime, Caption: optional(caption),
			Width: u32(width), Height: u32(height), ContextInfo: info}
	case "sticker":
		msg.StickerMessage = &waE2E.StickerMessage{URL: &up.URL, DirectPath: &up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256,
			FileEncSHA256: up.FileEncSHA256, FileLength: &up.FileLength, Mimetype: &mime, Width: u32(width), Height: u32(height), ContextInfo: info}
	case "video", "gif":
		gif := kind == "gif"
		media.Gif = gif
		msg.VideoMessage = &waE2E.VideoMessage{URL: &up.URL, DirectPath: &up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256,
			FileEncSHA256: up.FileEncSHA256, FileLength: &up.FileLength, Mimetype: &mime, Caption: optional(caption),
			Seconds: u32(seconds), Width: u32(width), Height: u32(height), GifPlayback: &gif, ContextInfo: info}
	case "voice", "audio":
		ptt := kind == "voice"
		media.Voice = ptt
		msg.AudioMessage = &waE2E.AudioMessage{URL: &up.URL, DirectPath: &up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256,
			FileEncSHA256: up.FileEncSHA256, FileLength: &up.FileLength, Mimetype: &mime, Seconds: u32(seconds), PTT: &ptt, ContextInfo: info}
	default:
		kind = "document"
		msg.DocumentMessage = &waE2E.DocumentMessage{URL: &up.URL, DirectPath: &up.DirectPath, MediaKey: up.MediaKey, FileSHA256: up.FileSHA256,
			FileEncSHA256: up.FileEncSHA256, FileLength: &up.FileLength, Mimetype: &mime, FileName: optional(fileName),
			Title: optional(fileName), Caption: optional(caption), ContextInfo: info}
	}
	return s.send(to, msg, Message{Kind: kind, Text: caption, Media: media, ReplyTo: quoteOf(reply)})
}

// SendReaction puts emoji on a message, or takes yours away when emoji is "".
func (s *Session) SendReaction(chat, targetID, targetSender string, targetFromMe bool, emoji string) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	sender := s.targetSender(targetSender, targetFromMe)
	_, err = s.sendRaw(to, s.client.BuildReaction(to, sender, targetID, emoji))
	return err
}

// Revoke deletes one of your messages for everyone.
func (s *Session) Revoke(chat, targetID, targetSender string, targetFromMe bool) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	sender := s.targetSender(targetSender, targetFromMe)
	_, err = s.sendRaw(to, s.client.BuildRevoke(to, sender, targetID))
	return err
}

// Edit changes the text of one of your messages.
func (s *Session) Edit(chat, targetID, text string) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	_, err = s.sendRaw(to, s.client.BuildEdit(to, targetID, &waE2E.Message{Conversation: proto.String(text)}))
	return err
}

// MarkRead sends read receipts for the messages in idsJSON (a JSON array), which
// sender sent in chat.
func (s *Session) MarkRead(chat, sender, idsJSON string, timestamp int64) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	from := to
	if sender != "" {
		if from, err = parseJID(sender); err != nil {
			return err
		}
	}
	var ids []string
	if err := json.Unmarshal([]byte(idsJSON), &ids); err != nil {
		return fmt.Errorf("ids are not a JSON array: %w", err)
	}
	if len(ids) == 0 {
		return nil
	}
	at := time.Now()
	if timestamp > 0 {
		at = time.UnixMilli(timestamp)
	}
	ctx, cancel := s.ctx()
	defer cancel()
	return wrap(s.client.MarkRead(ctx, ids, at, to, from))
}

// SetTyping tells the chat you are typing, or that you stopped.
func (s *Session) SetTyping(chat string, typing bool) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	state := types.ChatPresencePaused
	if typing {
		state = types.ChatPresenceComposing
	}
	ctx, cancel := s.ctx()
	defer cancel()
	return wrap(s.client.SendChatPresence(ctx, to, state, types.ChatPresenceMediaText))
}

// Download fetches and decrypts a message's media (mediaJSON is its Media) into destPath.
func (s *Session) Download(mediaJSON, destPath string) error {
	var media Media
	if err := json.Unmarshal([]byte(mediaJSON), &media); err != nil {
		return fmt.Errorf("media is not valid JSON: %w", err)
	}
	key, _ := base64.StdEncoding.DecodeString(media.MediaKey)
	sha, _ := base64.StdEncoding.DecodeString(media.FileSHA256)
	encSha, _ := base64.StdEncoding.DecodeString(media.FileEncSHA256)
	ctx, cancel := context.WithTimeout(s.log.WithContext(context.Background()), 5*time.Minute)
	defer cancel()
	data, err := s.client.DownloadMediaWithPath(ctx, media.DirectPath, encSha, sha, key, whatsmeow.MediaType(media.Type), "", false)
	if err != nil && expired(err) && media.MessageID != "" {
		data, err = s.downloadAgain(ctx, media, key, sha, encSha, err)
	}
	if err != nil {
		return wrap(err)
	}
	temp := destPath + ".part"
	if err := os.WriteFile(temp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(temp, destPath)
}

// expired is the answer WhatsApp's media servers give for a file they no longer hold.
func expired(err error) bool {
	return errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith403) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith404) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith410)
}

// downloadAgain is WhatsApp's own "media retry": the servers have dropped the file (older
// voice notes and pictures from history, for one; owner, Gate G3), so the phone is asked to
// upload it again and the new path is fetched. first is the error the plain download gave.
func (s *Session) downloadAgain(ctx context.Context, media Media, key, sha, encSha []byte, first error) ([]byte, error) {
	chat, err := parseJID(media.Chat)
	if err != nil {
		return nil, first
	}
	info := &types.MessageInfo{
		MessageSource: types.MessageSource{Chat: chat, IsFromMe: media.FromMe, IsGroup: isGroup(chat)},
		ID:            media.MessageID,
	}
	if sender, perr := parseJID(media.Sender); perr == nil {
		info.Sender = sender
	}
	answer := make(chan *events.MediaRetry, 1)
	s.mu.Lock()
	s.retries[media.MessageID] = answer
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.retries, media.MessageID)
		s.mu.Unlock()
	}()
	if err := s.client.SendMediaRetryReceipt(ctx, info, key); err != nil {
		return nil, fmt.Errorf("%w (and the phone could not be asked for it again: %v)", first, err)
	}
	select {
	case evt := <-answer:
		note, err := whatsmeow.DecryptMediaRetryNotification(evt, key)
		if err != nil {
			return nil, fmt.Errorf("the phone's answer could not be read: %w", err)
		}
		if note.GetResult() != waMmsRetry.MediaRetryNotification_SUCCESS || note.GetDirectPath() == "" {
			return nil, fmt.Errorf("GONE: the phone no longer has this file (%s)", note.GetResult())
		}
		return s.client.DownloadMediaWithPath(ctx, note.GetDirectPath(), encSha, sha, key, whatsmeow.MediaType(media.Type), "", false)
	case <-time.After(retryWait):
		return nil, fmt.Errorf("the phone did not answer the request for this file: %w", first)
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// RequestHistory asks the phone for up to count messages older than the given one in
// chat. They arrive as a "history" event of sync type ON_DEMAND.
func (s *Session) RequestHistory(chat, lastID string, lastTimestamp int64, lastFromMe bool, count int) error {
	to, err := parseJID(chat)
	if err != nil {
		return err
	}
	if s.client.Store.ID == nil {
		return ErrNotLoggedIn
	}
	s.mu.Lock()
	if key, ok := s.historyKeys[to.String()]; ok {
		if parsed, perr := types.ParseJID(key); perr == nil {
			to = parsed
		}
	}
	s.mu.Unlock()
	last := &types.MessageInfo{
		MessageSource: types.MessageSource{Chat: to, IsFromMe: lastFromMe, IsGroup: isGroup(to)},
		ID:            lastID,
		Timestamp:     time.UnixMilli(lastTimestamp),
	}
	ctx, cancel := s.ctx()
	defer cancel()
	msg := s.client.BuildHistorySyncRequest(last, count)
	_, err = s.client.SendMessage(ctx, s.client.Store.ID.ToNonAD(), msg, whatsmeow.SendRequestExtra{Peer: true})
	return wrap(err)
}

// CheckNumber returns the user id for an international phone number on WhatsApp, or "".
func (s *Session) CheckNumber(phone string) (string, error) {
	ctx, cancel := s.ctx()
	defer cancel()
	found, err := s.client.IsOnWhatsApp(ctx, []string{phone})
	if err != nil {
		return "", wrap(err)
	}
	for _, f := range found {
		if f.IsIn {
			return f.JID.ToNonAD().String(), nil
		}
	}
	return "", nil
}

// CreateGroup makes a group with the user ids in participantsJSON (a JSON array).
func (s *Session) CreateGroup(name, participantsJSON string) (string, error) {
	var ids []string
	if err := json.Unmarshal([]byte(participantsJSON), &ids); err != nil {
		return "", fmt.Errorf("participants are not a JSON array: %w", err)
	}
	req := whatsmeow.ReqCreateGroup{Name: name}
	for _, id := range ids {
		jid, err := parseJID(id)
		if err != nil {
			return "", err
		}
		req.Participants = append(req.Participants, jid)
	}
	ctx, cancel := s.ctx()
	defer cancel()
	info, err := s.client.CreateGroup(ctx, req)
	if err != nil {
		return "", wrap(err)
	}
	return marshal(convertGroup(info, s.me(), s.nameOf))
}

// Block blocks a user on WhatsApp.
func (s *Session) Block(jid string) error {
	user, err := parseJID(jid)
	if err != nil {
		return err
	}
	ctx, cancel := s.ctx()
	defer cancel()
	_, err = s.client.UpdateBlocklist(ctx, user, events.BlocklistChangeActionBlock, "")
	return wrap(err)
}

// ProfilePictureURL is a link to a user's or group's picture, or "" when there is none.
func (s *Session) ProfilePictureURL(jid string) string {
	who, err := parseJID(jid)
	if err != nil {
		return ""
	}
	ctx, cancel := s.ctx()
	defer cancel()
	info, err := s.client.GetProfilePictureInfo(ctx, who, &whatsmeow.GetProfilePictureParams{Preview: true})
	if err != nil || info == nil {
		return ""
	}
	return info.URL
}

// --- events ---

func (s *Session) handleEvent(raw any) {
	switch evt := raw.(type) {
	case *events.Connected:
		s.onConnected()
	case *events.Disconnected:
		s.emit(map[string]any{"type": "disconnected"})
	case *events.PairSuccess:
		s.emit(map[string]any{"type": "pairSuccess", "id": evt.ID.ToNonAD().String(), "phone": evt.ID.User})
	case *events.PairError:
		s.emit(map[string]any{"type": "pairError", "error": evt.Error.Error()})
	case *events.LoggedOut:
		s.emit(map[string]any{"type": "loggedOut", "reason": evt.Reason.String()})
	case *events.StreamReplaced:
		s.emit(map[string]any{"type": "streamReplaced"})
	case *events.TemporaryBan:
		s.emit(map[string]any{"type": "temporaryBan", "reason": evt.Code.String(), "expireSeconds": int64(evt.Expire.Seconds())})
	case *events.ClientOutdated:
		s.emit(map[string]any{"type": "clientOutdated"})
	case *events.KeepAliveTimeout:
		s.emit(map[string]any{"type": "keepAliveTimeout", "errors": evt.ErrorCount})
	case *events.ConnectFailure:
		s.emit(map[string]any{"type": "connectFailure", "reason": evt.Reason.String(), "message": evt.Message})
	case *events.OfflineSyncCompleted:
		s.emit(map[string]any{"type": "offlineSyncDone", "count": evt.Count})
	case *events.Message:
		// Housekeeping between your own devices (history notices, key shares, sync answers)
		// is not a message to anyone; it must not turn into a chat (owner, Gate G3).
		if evt.Info.Category == "peer" {
			return
		}
		msg := convertMessage(evt, s.phoneOf, s.canon)
		if msg.Kind == "skip" {
			return
		}
		s.emit(map[string]any{"type": "message", "message": msg})
	case *events.MediaRetry:
		s.mu.Lock()
		waiting := s.retries[evt.MessageID]
		s.mu.Unlock()
		if waiting != nil {
			select {
			case waiting <- evt:
			default:
			}
		}
	case *events.AppStateSyncComplete:
		// The phone's contact list has arrived (or changed): names can replace numbers.
		if evt.Name == appstate.WAPatchCriticalUnblockLow {
			s.forgetNames("")
			s.emit(map[string]any{"type": "contacts"})
		}
	case *events.Contact:
		s.forgetNames(evt.JID.ToNonAD().String())
		s.contactsSoon()
	case *events.UndecryptableMessage:
		s.emit(map[string]any{"type": "undecryptable", "id": evt.Info.ID, "chat": evt.Info.Chat.String(),
			"sender": evt.Info.Sender.ToNonAD().String(), "timestamp": millis(evt.Info.Timestamp), "fromMe": evt.Info.IsFromMe})
	case *events.Receipt:
		s.emit(map[string]any{"type": "receipt", "receipt": convertReceipt(evt, s.canon)})
	case *events.ChatPresence:
		s.emit(map[string]any{"type": "typing", "chat": s.canon(evt.Chat).String(), "sender": s.canon(evt.Sender).String(),
			"typing": evt.State == types.ChatPresenceComposing})
	case *events.HistorySync:
		s.onHistory(evt)
	case *events.JoinedGroup:
		s.emit(map[string]any{"type": "group", "chat": convertGroup(&evt.GroupInfo, s.me(), s.nameOf)})
	case *events.GroupInfo:
		s.refreshGroup(evt.JID)
	case *events.MarkChatAsRead:
		s.emit(map[string]any{"type": "chatRead", "chat": s.canon(evt.JID).String(), "read": evt.Action.GetRead()})
	case *events.PushName:
		s.emit(map[string]any{"type": "pushName", "id": evt.JID.ToNonAD().String(), "name": evt.NewPushName})
	default:
		s.log.Trace().Type("event_type", raw).Msg("Unhandled whatsmeow event")
	}
}

func (s *Session) onConnected() {
	ctx, cancel := s.ctx()
	defer cancel()
	// The phone's contact list (names for numbers) comes as "app state" that the client
	// must ask for; the library does not on its own. First time only per store: later
	// changes are pushed (owner, Gate G7: chats named by number).
	go s.fetchContactList()
	// Presence must be sent once, or chat presence (typing) and read receipts stay queued.
	if s.client.Store.PushName != "" {
		if err := s.client.SendPresence(ctx, types.PresenceAvailable); err != nil {
			s.log.Warn().Err(err).Msg("Could not send presence")
		}
	}
	s.emit(map[string]any{"type": "connected", "id": s.OwnID(), "phone": s.OwnPhone(), "lid": s.OwnLID(), "pushName": s.PushName()})
}

func (s *Session) fetchContactList() {
	ctx, cancel := context.WithTimeout(s.log.WithContext(context.Background()), 2*time.Minute)
	defer cancel()
	for _, name := range []appstate.WAPatchName{
		appstate.WAPatchCriticalUnblockLow, appstate.WAPatchCriticalBlock,
		appstate.WAPatchRegularLow, appstate.WAPatchRegularHigh, appstate.WAPatchRegular,
	} {
		if err := s.client.FetchAppState(ctx, name, true, true); err != nil {
			s.log.Warn().Err(err).Str("name", string(name)).Msg("Could not fetch the phone's app state")
		}
	}
}

func (s *Session) refreshGroup(jid types.JID) {
	ctx, cancel := s.ctx()
	defer cancel()
	info, err := s.client.GetGroupInfo(ctx, jid)
	if err != nil {
		s.log.Warn().Err(err).Str("group", jid.String()).Msg("Could not fetch the changed group")
		return
	}
	s.emit(map[string]any{"type": "group", "chat": convertGroup(info, s.me(), s.nameOf)})
}

// onHistory emits one "history" event per conversation in the sync, with its messages.
func (s *Session) onHistory(evt *events.HistorySync) {
	data := evt.Data
	syncType := data.GetSyncType().String()
	for _, conv := range data.GetConversations() {
		chatJID, err := types.ParseJID(conv.GetID())
		if err != nil {
			continue
		}
		// One chat per person: the phone-number form, whichever address the phone keyed it by.
		canonical := s.canon(chatJID)
		if pn, perr := types.ParseJID(conv.GetPnJID()); perr == nil && !pn.IsEmpty() && chatJID.Server == types.HiddenUserServer {
			canonical = pn.ToNonAD()
		}
		if canonical != chatJID {
			s.mu.Lock()
			s.historyKeys[canonical.String()] = chatJID.String()
			s.mu.Unlock()
		}
		chat := Chat{
			ID:       canonical.String(),
			Name:     conv.GetName(),
			IsGroup:  isGroup(chatJID),
			Unread:   int(conv.GetUnreadCount()),
			LastAt:   int64(conv.GetConversationTimestamp()) * 1000,
			Archived: conv.GetArchived(),
			Pinned:   conv.GetPinned() > 0,
		}
		if conv.GetLastMsgTimestamp() > 0 {
			chat.LastAt = int64(conv.GetLastMsgTimestamp()) * 1000
		}
		if conv.GetIsParentGroup() {
			chat.IsCommunity = true
		}
		if parent := conv.GetParentGroupID(); parent != "" {
			chat.CommunityID = parent
		}
		for _, p := range conv.GetParticipant() {
			member, err := types.ParseJID(p.GetUserJID())
			if err != nil {
				continue
			}
			member = s.canon(member)
			entry := Participant{ID: member.String(), IsAdmin: p.GetRank() != 0, Name: s.nameOf(member), IsMe: sameUser(member, s.me())}
			if member.Server == types.DefaultUserServer {
				entry.Phone = member.User
			} else {
				entry.Phone = s.phoneOf(member)
			}
			chat.Participants = append(chat.Participants, entry)
		}
		if chat.Participants == nil {
			chat.Participants = []Participant{}
		}
		messages := make([]Message, 0, len(conv.GetMessages()))
		for _, hm := range conv.GetMessages() {
			parsed, err := s.client.ParseWebMessage(chatJID, hm.GetMessage())
			if err != nil {
				continue
			}
			converted := convertMessage(parsed, s.phoneOf, s.canon)
			if converted.Kind == "skip" || parsed.Info.Category == "peer" {
				continue
			}
			messages = append(messages, converted)
		}
		s.emit(map[string]any{"type": "history", "syncType": syncType, "progress": data.GetProgress(), "chat": chat, "messages": messages})
	}
	s.emit(map[string]any{"type": "historyChunk", "syncType": syncType, "progress": data.GetProgress(), "chats": len(data.GetConversations())})
}

func convertReceipt(evt *events.Receipt, canon func(types.JID) types.JID) Receipt {
	kind := "delivered"
	switch evt.Type {
	case types.ReceiptTypeRead, types.ReceiptTypeReadSelf:
		kind = "read"
	case types.ReceiptTypePlayed, types.ReceiptTypePlayedSelf:
		kind = "played"
	}
	return Receipt{
		Chat:      canon(evt.Chat).String(),
		Sender:    canon(evt.Sender).String(),
		IDs:       append([]string{}, evt.MessageIDs...),
		Kind:      kind,
		Timestamp: millis(evt.Timestamp),
		FromMe:    evt.IsFromMe,
	}
}

// --- helpers ---

func (s *Session) send(to types.JID, msg *waE2E.Message, shape Message) (string, error) {
	resp, err := s.sendRaw(to, msg)
	if err != nil {
		return "", err
	}
	shape.ID = resp.ID
	shape.Chat = to.String()
	shape.Sender = s.OwnID()
	shape.SenderPhone = s.OwnPhone()
	shape.FromMe = true
	shape.Timestamp = millis(resp.Timestamp)
	shape.Status = "sent"
	return marshal(shape)
}

func (s *Session) sendRaw(to types.JID, msg *waE2E.Message) (whatsmeow.SendResponse, error) {
	if s.client.Store.ID == nil {
		return whatsmeow.SendResponse{}, ErrNotLoggedIn
	}
	ctx, cancel := context.WithTimeout(s.log.WithContext(context.Background()), 2*time.Minute)
	defer cancel()
	resp, err := s.client.SendMessage(ctx, to, msg)
	return resp, wrap(err)
}

func (s *Session) contextFor(chat types.JID, reply *ReplyRequest) *waE2E.ContextInfo {
	if reply == nil {
		return nil
	}
	sender := s.targetSender(reply.Sender, reply.FromMe)
	info := &waE2E.ContextInfo{
		StanzaID:      proto.String(reply.ID),
		Participant:   proto.String(sender.ToNonAD().String()),
		QuotedMessage: &waE2E.Message{Conversation: proto.String(reply.Text)},
	}
	if isGroup(chat) {
		info.RemoteJID = proto.String(chat.String())
	}
	return info
}

func (s *Session) targetSender(sender string, fromMe bool) types.JID {
	if fromMe || sender == "" {
		return s.me()
	}
	jid, err := parseJID(sender)
	if err != nil {
		return s.me()
	}
	return jid
}

func (s *Session) me() types.JID {
	if s.client.Store.ID == nil {
		return types.EmptyJID
	}
	return s.client.Store.ID.ToNonAD()
}

func (s *Session) nameOf(jid types.JID) string {
	key := jid.ToNonAD().String()
	s.mu.Lock()
	cached, ok := s.names[key]
	s.mu.Unlock()
	if ok {
		return cached
	}
	ctx, cancel := s.ctx()
	defer cancel()
	info, err := s.client.Store.Contacts.GetContact(ctx, jid.ToNonAD())
	name := ""
	if err == nil {
		name = contactName(info)
	}
	if name != "" {
		// A missing name is not remembered: the contact list may not have synced yet.
		s.mu.Lock()
		s.names[key] = name
		s.mu.Unlock()
	}
	return name
}

// forgetNames drops one cached name, or all of them when key is "".
func (s *Session) forgetNames(key string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if key == "" {
		s.names = make(map[string]string)
	} else {
		delete(s.names, key)
	}
}

// contactsSoon announces changed contacts once a burst of changes has settled.
func (s *Session) contactsSoon() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.contactsTimer != nil {
		s.contactsTimer.Stop()
	}
	s.contactsTimer = time.AfterFunc(2*time.Second, func() { s.emit(map[string]any{"type": "contacts"}) })
}

// canon is the one address PingMe uses for a user: the phone-number form whenever the
// store knows it for a hidden id, so a person stays one chat whichever of their two
// addresses a message, receipt, or typing notice used (owner, Gate G3).
func (s *Session) canon(jid types.JID) types.JID {
	if jid.Server != types.HiddenUserServer {
		return jid.ToNonAD()
	}
	ctx, cancel := s.ctx()
	defer cancel()
	pn, err := s.client.Store.LIDs.GetPNForLID(ctx, jid.ToNonAD())
	if err != nil || pn.IsEmpty() {
		return jid.ToNonAD()
	}
	return pn.ToNonAD()
}

func (s *Session) phoneOf(jid types.JID) string {
	if jid.Server == types.DefaultUserServer {
		return jid.User
	}
	if jid.Server != types.HiddenUserServer {
		return ""
	}
	ctx, cancel := s.ctx()
	defer cancel()
	pn, err := s.client.Store.LIDs.GetPNForLID(ctx, jid.ToNonAD())
	if err != nil || pn.IsEmpty() {
		return ""
	}
	return pn.User
}

func contactName(info types.ContactInfo) string {
	switch {
	case info.FullName != "":
		return info.FullName
	case info.FirstName != "":
		return info.FirstName
	case info.BusinessName != "":
		return info.BusinessName
	default:
		return info.PushName
	}
}

func quoteOf(reply *ReplyRequest) *Quote {
	if reply == nil {
		return nil
	}
	return &Quote{ID: reply.ID, Sender: reply.Sender, Text: reply.Text}
}

func parseReply(replyJSON string) (*ReplyRequest, error) {
	if replyJSON == "" {
		return nil, nil
	}
	var reply ReplyRequest
	if err := json.Unmarshal([]byte(replyJSON), &reply); err != nil {
		return nil, fmt.Errorf("reply is not valid JSON: %w", err)
	}
	if reply.ID == "" {
		return nil, nil
	}
	return &reply, nil
}

func parseJID(id string) (types.JID, error) {
	jid, err := types.ParseJID(id)
	if err != nil {
		return types.EmptyJID, fmt.Errorf("%w: %q is not a WhatsApp id", ErrRejected, id)
	}
	return jid, nil
}

func (s *Session) ctx() (context.Context, context.CancelFunc) {
	return context.WithTimeout(s.log.WithContext(context.Background()), requestTimeout)
}

func (s *Session) emit(event map[string]any) {
	data, err := json.Marshal(event)
	if err != nil {
		s.log.Err(err).Msg("Could not encode an event")
		return
	}
	if s.sink != nil {
		s.sink.OnEvent(string(data))
	}
}

func wrap(err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, whatsmeow.ErrNotLoggedIn):
		return fmt.Errorf("%w: %w", ErrNotLoggedIn, err)
	case errors.Is(err, whatsmeow.ErrNotConnected), errors.Is(err, whatsmeow.ErrClientIsNil):
		return fmt.Errorf("%w: %w", ErrNotConnected, err)
	default:
		return err
	}
}

func marshal(v any) (string, error) {
	data, err := json.Marshal(v)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

func optional(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

func u32(v int64) *uint32 {
	if v <= 0 {
		return nil
	}
	n := uint32(v)
	return &n
}

// Unused-import guard for waCommon, which keyOf in convert.go uses.
var _ = waCommon.MessageKey{}
