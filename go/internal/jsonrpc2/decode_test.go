package jsonrpc2

import (
	"encoding/json"
	"errors"
	"regexp"
	"testing"
)

// ---- decodeMessage ----

func TestDecodeMessage_ValidRequest(t *testing.T) {
	data := []byte(`{"jsonrpc":"2.0","id":"1","method":"foo","params":{"a":1}}`)
	msg, err := decodeMessage(data)
	if err != nil {
		t.Fatalf("decodeMessage: %v", err)
	}
	req, ok := msg.(*Request)
	if !ok {
		t.Fatalf("expected *Request, got %T", msg)
	}
	if req.Method != "foo" {
		t.Errorf("Method = %q, want %q", req.Method, "foo")
	}
	if !req.IsCall() {
		t.Error("expected IsCall() = true for request with id")
	}
}

func TestDecodeMessage_Notification(t *testing.T) {
	// A request without an ID is a notification.
	data := []byte(`{"jsonrpc":"2.0","method":"notify","params":{}}`)
	msg, err := decodeMessage(data)
	if err != nil {
		t.Fatalf("decodeMessage: %v", err)
	}
	req, ok := msg.(*Request)
	if !ok {
		t.Fatalf("expected *Request, got %T", msg)
	}
	if req.IsCall() {
		t.Error("expected IsCall() = false for notification")
	}
}

func TestDecodeMessage_ValidResponseResult(t *testing.T) {
	data := []byte(`{"jsonrpc":"2.0","id":"42","result":{"ok":true}}`)
	msg, err := decodeMessage(data)
	if err != nil {
		t.Fatalf("decodeMessage: %v", err)
	}
	resp, ok := msg.(*Response)
	if !ok {
		t.Fatalf("expected *Response, got %T", msg)
	}
	if resp.Error != nil {
		t.Errorf("expected no error in response, got %v", resp.Error)
	}
	if string(resp.Result) != `{"ok":true}` {
		t.Errorf("Result = %q, want %q", resp.Result, `{"ok":true}`)
	}
}

func TestDecodeMessage_ValidResponseError(t *testing.T) {
	data := []byte(`{"jsonrpc":"2.0","id":"99","error":{"code":-32601,"message":"not found"}}`)
	msg, err := decodeMessage(data)
	if err != nil {
		t.Fatalf("decodeMessage: %v", err)
	}
	resp, ok := msg.(*Response)
	if !ok {
		t.Fatalf("expected *Response, got %T", msg)
	}
	if resp.Error == nil {
		t.Fatal("expected error in response, got nil")
	}
	if resp.Error.Code != -32601 {
		t.Errorf("Error.Code = %d, want -32601", resp.Error.Code)
	}
}

func TestDecodeMessage_WrongVersion(t *testing.T) {
	data := []byte(`{"jsonrpc":"1.0","id":"1","method":"foo","params":{}}`)
	_, err := decodeMessage(data)
	if err == nil {
		t.Fatal("expected error for wrong JSON-RPC version")
	}
}

func TestDecodeMessage_BothResultAndError(t *testing.T) {
	data := []byte(`{"jsonrpc":"2.0","id":"1","result":{},"error":{"code":-1,"message":"x"}}`)
	_, err := decodeMessage(data)
	if err == nil {
		t.Fatal("expected error for response with both result and error")
	}
	if !errors.Is(err, ErrInvalidRequest) {
		t.Errorf("expected ErrInvalidRequest, got %v", err)
	}
}

func TestDecodeMessage_NeitherResultNorError(t *testing.T) {
	data := []byte(`{"jsonrpc":"2.0","id":"1"}`)
	_, err := decodeMessage(data)
	if err == nil {
		t.Fatal("expected error for response with neither result nor error")
	}
	if !errors.Is(err, ErrInvalidRequest) {
		t.Errorf("expected ErrInvalidRequest, got %v", err)
	}
}

func TestDecodeMessage_InvalidJSON(t *testing.T) {
	_, err := decodeMessage([]byte(`not json`))
	if err == nil {
		t.Fatal("expected error for invalid JSON")
	}
}

// ---- NotificationHandlerFor ----

func TestNotificationHandlerFor_ValidParams(t *testing.T) {
	type Params struct {
		Name string `json:"name"`
	}

	var received Params
	handler := NotificationHandlerFor(func(p Params) {
		received = p
	})

	params, _ := json.Marshal(Params{Name: "world"})
	result, rpcErr := handler(params)
	if rpcErr != nil {
		t.Fatalf("handler returned error: %v", rpcErr)
	}
	if result != nil {
		t.Errorf("notification handler should return nil result, got %s", result)
	}
	if received.Name != "world" {
		t.Errorf("received.Name = %q, want %q", received.Name, "world")
	}
}

func TestNotificationHandlerFor_InvalidParams(t *testing.T) {
	handler := NotificationHandlerFor(func(_ struct{ N int }) {})
	_, rpcErr := handler([]byte(`not json`))
	if rpcErr == nil {
		t.Fatal("expected error for invalid params")
	}
	if rpcErr.Code != ErrInvalidParams.Code {
		t.Errorf("error code = %d, want %d", rpcErr.Code, ErrInvalidParams.Code)
	}
}

func TestNotificationHandlerFor_PointerReceiver(t *testing.T) {
	type Msg struct{ Text string }
	var got *Msg
	handler := NotificationHandlerFor(func(p *Msg) { got = p })

	data, _ := json.Marshal(&Msg{Text: "hi"})
	_, rpcErr := handler(data)
	if rpcErr != nil {
		t.Fatalf("unexpected error: %v", rpcErr)
	}
	if got == nil || got.Text != "hi" {
		t.Errorf("got = %v, want &{hi}", got)
	}
}

// ---- RequestHandlerFor ----

func TestRequestHandlerFor_Success(t *testing.T) {
	type In struct{ X int }
	type Out struct{ Y int }

	handler := RequestHandlerFor(func(in In) (Out, *Error) {
		return Out{Y: in.X * 2}, nil
	})

	params, _ := json.Marshal(In{X: 21})
	result, rpcErr := handler(params)
	if rpcErr != nil {
		t.Fatalf("handler error: %v", rpcErr)
	}

	var out Out
	if err := json.Unmarshal(result, &out); err != nil {
		t.Fatalf("unmarshal result: %v", err)
	}
	if out.Y != 42 {
		t.Errorf("out.Y = %d, want 42", out.Y)
	}
}

func TestRequestHandlerFor_InvalidParams(t *testing.T) {
	type In struct{ X int }
	handler := RequestHandlerFor(func(in In) (struct{}, *Error) { return struct{}{}, nil })

	_, rpcErr := handler([]byte(`not json`))
	if rpcErr == nil {
		t.Fatal("expected error for invalid params")
	}
	if rpcErr.Code != ErrInvalidParams.Code {
		t.Errorf("error code = %d, want %d", rpcErr.Code, ErrInvalidParams.Code)
	}
}

func TestRequestHandlerFor_HandlerError(t *testing.T) {
	type In struct{}
	handler := RequestHandlerFor(func(_ In) (struct{}, *Error) {
		return struct{}{}, &Error{Code: -32000, Message: "custom error"}
	})

	_, rpcErr := handler([]byte(`{}`))
	if rpcErr == nil {
		t.Fatal("expected error from handler")
	}
	if rpcErr.Code != -32000 {
		t.Errorf("error code = %d, want -32000", rpcErr.Code)
	}
}

// ---- generateUUID ----

var uuidRegex = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

func TestGenerateUUID_Format(t *testing.T) {
	id := generateUUID()
	if !uuidRegex.MatchString(id) {
		t.Errorf("generateUUID() = %q, does not match UUID v4 format", id)
	}
}

func TestGenerateUUID_Unique(t *testing.T) {
	const n = 100
	seen := make(map[string]bool, n)
	for i := 0; i < n; i++ {
		id := generateUUID()
		if seen[id] {
			t.Fatalf("generateUUID() produced duplicate: %q", id)
		}
		seen[id] = true
	}
}

// ---- Error.Error() ----

func TestError_ErrorString(t *testing.T) {
	e := &Error{Code: -32700, Message: "parse error"}
	got := e.Error()
	if got == "" {
		t.Error("Error.Error() returned empty string")
	}
}

// ---- Request.IsCall ----

func TestRequest_IsCall_WithID(t *testing.T) {
	r := &Request{ID: json.RawMessage(`"1"`)}
	if !r.IsCall() {
		t.Error("expected IsCall() = true when ID is set")
	}
}

func TestRequest_IsCall_WithoutID(t *testing.T) {
	r := &Request{}
	if r.IsCall() {
		t.Error("expected IsCall() = false when ID is absent")
	}
}
