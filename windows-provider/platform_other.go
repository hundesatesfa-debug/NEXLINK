//go:build !windows

package main

import "errors"

func isProcessElevated() bool {
	return false
}

func relaunchElevated(_ []string) error {
	return errors.New("UAC elevation is only supported on Windows")
}

func openDesktopAppWindow(_ string) {}
