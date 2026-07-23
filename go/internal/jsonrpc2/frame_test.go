package jsonrpc2

import (
	"bytes"
	"fmt"
	"io"
	"strings"
	"testing"
)

// roundTrip writes data via headerWriter and reads it back via headerReader.
func roundTrip(t *testing.T, payload []byte) []byte {
	t.Helper()
	var buf bytes.Buffer
	w := newHeaderWriter(&buf)
	if err := w.Write(payload); err != nil {
		t.Fatalf("headerWriter.Write: %v", err)
	}
	r := newHeaderReader(&buf)
	got, err := r.Read()
	if err != nil {
		t.Fatalf("headerReader.Read: %v", err)
	}
	return got
}

func TestFrameRoundTrip_Simple(t *testing.T) {
	payload := []byte(`{"jsonrpc":"2.0","method":"ping","params":{}}`)
	got := roundTrip(t, payload)
	if !bytes.Equal(got, payload) {
		t.Errorf("round-trip mismatch: got %q, want %q", got, payload)
	}
}

func TestFrameRoundTrip_Empty(t *testing.T) {
	// An empty body should still be preserved — the writer emits Content-Length: 0
	// which is an error on read, so use a minimal non-empty payload instead.
	payload := []byte("{}")
	got := roundTrip(t, payload)
	if !bytes.Equal(got, payload) {
		t.Errorf("round-trip mismatch: got %q, want %q", got, payload)
	}
}

func TestFrameRoundTrip_LargePayload(t *testing.T) {
	payload := []byte(strings.Repeat("x", 64*1024))
	got := roundTrip(t, payload)
	if !bytes.Equal(got, payload) {
		t.Errorf("large round-trip: length mismatch: got %d, want %d", len(got), len(payload))
	}
}

func TestFrameRoundTrip_MultipleFrames(t *testing.T) {
	var buf bytes.Buffer
	w := newHeaderWriter(&buf)
	messages := [][]byte{
		[]byte(`{"jsonrpc":"2.0","method":"a","params":{}}`),
		[]byte(`{"jsonrpc":"2.0","method":"b","params":{}}`),
		[]byte(`{"jsonrpc":"2.0","method":"c","params":{}}`),
	}
	for _, m := range messages {
		if err := w.Write(m); err != nil {
			t.Fatalf("Write: %v", err)
		}
	}

	r := newHeaderReader(&buf)
	for i, want := range messages {
		got, err := r.Read()
		if err != nil {
			t.Fatalf("Read[%d]: %v", i, err)
		}
		if !bytes.Equal(got, want) {
			t.Errorf("frame[%d]: got %q, want %q", i, got, want)
		}
	}
}

func TestHeaderReader_CleanEOF(t *testing.T) {
	r := newHeaderReader(strings.NewReader(""))
	_, err := r.Read()
	if err != io.EOF {
		t.Errorf("empty stream: got %v, want io.EOF", err)
	}
}

func TestHeaderReader_UnexpectedEOF_MidHeader(t *testing.T) {
	r := newHeaderReader(strings.NewReader("Content-Length: 10\r\n"))
	// No blank line after header — stream ends unexpectedly.
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for mid-header EOF, got nil")
	}
}

func TestHeaderReader_MissingContentLength(t *testing.T) {
	r := newHeaderReader(strings.NewReader("X-Custom: ignored\r\n\r\n"))
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for missing Content-Length, got nil")
	}
	if !strings.Contains(err.Error(), "Content-Length") {
		t.Errorf("error should mention Content-Length, got %v", err)
	}
}

func TestHeaderReader_InvalidContentLength(t *testing.T) {
	r := newHeaderReader(strings.NewReader("Content-Length: not-a-number\r\n\r\n"))
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for non-numeric Content-Length, got nil")
	}
}

func TestHeaderReader_ZeroContentLength(t *testing.T) {
	r := newHeaderReader(strings.NewReader("Content-Length: 0\r\n\r\n"))
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for zero Content-Length, got nil")
	}
}

func TestHeaderReader_NegativeContentLength(t *testing.T) {
	r := newHeaderReader(strings.NewReader("Content-Length: -1\r\n\r\n"))
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for negative Content-Length, got nil")
	}
}

func TestHeaderReader_UnknownHeadersIgnored(t *testing.T) {
	body := []byte(`{}`)
	frame := fmt.Sprintf("X-Custom-Header: hello\r\nContent-Length: %d\r\n\r\n%s", len(body), body)
	r := newHeaderReader(strings.NewReader(frame))
	got, err := r.Read()
	if err != nil {
		t.Fatalf("Read: %v", err)
	}
	if !bytes.Equal(got, body) {
		t.Errorf("got %q, want %q", got, body)
	}
}

func TestHeaderReader_InvalidHeaderLine_NoColon(t *testing.T) {
	r := newHeaderReader(strings.NewReader("NoColonHeader\r\n\r\n"))
	_, err := r.Read()
	if err == nil {
		t.Fatal("expected error for header line without colon, got nil")
	}
}
