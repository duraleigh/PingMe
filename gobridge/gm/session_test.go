// SPDX-License-Identifier: AGPL-3.0-or-later

package gm

import (
	"errors"
	"fmt"
	"testing"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/events"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/gmproto"
)

func TestADeadPairingAsksToPairAgainAndAHiccupDoesNot(t *testing.T) {
	cases := map[string]error{
		"invalidCredentials": fmt.Errorf("poll: %w", events.ErrInvalidCredentials),
		"keysRejected":       fmt.Errorf("%w: %d data events in a row failed to decrypt", libgm.ErrPairingKeysRejected, 3),
		"permissionDenied":   fmt.Errorf("%w: %w", libgm.ErrPairingPermissionDenied, errors.New("http 403")),
		"":                   errors.New("connection reset by peer"),
	}
	for want, err := range cases {
		if got := unpairedReason(err); got != want {
			t.Errorf("unpairedReason(%v) = %q, want %q", err, got, want)
		}
	}
	if got := unpairedReason(errors.New("http 401 while polling")); got != "invalidCredentials" {
		t.Errorf("a 401 while polling gave %q", got)
	}
}

func TestBlockingAsksThePhoneAsMessagesForWebDoes(t *testing.T) {
	conv := sampleConversation()
	block := blockRequest(conv, false)
	if block.GetAction() != gmproto.ConversationActionStatus_BLOCK || block.GetConversationID() != "12" {
		t.Fatalf("unexpected block request: %v", block)
	}
	if !block.GetAction5().GetField2() || block.GetDeleteData().GetConversationID() != "12" {
		t.Fatalf("the block request lacks what the phone expects: %v", block)
	}
	if got := block.GetDeleteData().GetPhone(); got != "+15555550123" {
		t.Fatalf("the other person's number should be named, got %q", got)
	}
	if spam := blockRequest(conv, true); spam.GetAction() != gmproto.ConversationActionStatus_BLOCK_AND_REPORT {
		t.Fatalf("reporting spam should block and report, got %v", spam.GetAction())
	}
	conv.IsGroupChat = true
	if group := blockRequest(conv, false); group.GetDeleteData().Phone != nil {
		t.Fatalf("a group names no one number, got %q", group.GetDeleteData().GetPhone())
	}
}
