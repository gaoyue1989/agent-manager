package service

import "testing"

func TestEscapeLike(t *testing.T) {
	got := escapeLike("a_b%c!d")
	want := "a!_b!%c!!d"
	if got != want {
		t.Fatalf("escapeLike mismatch: got %q, want %q", got, want)
	}
}
