// SPDX-License-Identifier: AGPL-3.0-or-later

package gm

import (
	"errors"
	"fmt"
	"testing"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/events"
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
