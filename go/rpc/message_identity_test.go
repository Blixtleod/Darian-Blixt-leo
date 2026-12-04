package rpc

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestUserMessageDataPreservesResponseSchemaPropertyOrder(t *testing.T) {
	const schema = `{"type":"json_schema","jsonSchema":{"schema":{"properties":{"b":{},"a":{}}}}}`
	var message UserMessageData
	if err := json.Unmarshal([]byte(`{"content":"hello","responsesTextFormat":{"initialFormat":`+schema+`,"format":`+schema+`}}`), &message); err != nil {
		t.Fatal(err)
	}
	encoded, err := json.Marshal(message)
	if err != nil {
		t.Fatal(err)
	}
	for _, field := range []string{"initialFormat", "format"} {
		if !strings.Contains(string(encoded), `"`+field+`":`+schema) {
			t.Errorf("%s lost schema property order: %s", field, encoded)
		}
	}
}

func TestUserMessageDataUnmarshalClearsOmittedFieldsOnReuse(t *testing.T) {
	var message UserMessageData
	if err := json.Unmarshal([]byte(`{"content":"first","source":"cron"}`), &message); err != nil {
		t.Fatalf("first unmarshal: %v", err)
	}
	if message.Source == nil || *message.Source != "cron" {
		t.Fatalf("first Source = %v, want %q", message.Source, "cron")
	}
	if err := json.Unmarshal([]byte(`{"content":"second"}`), &message); err != nil {
		t.Fatalf("second unmarshal: %v", err)
	}
	if message.Content != "second" {
		t.Fatalf("second Content = %q, want %q", message.Content, "second")
	}
	if message.Source != nil {
		t.Fatalf("second Source = %q, want nil", *message.Source)
	}
}
