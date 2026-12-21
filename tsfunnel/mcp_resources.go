package main

import (
	_ "embed"
	"log"
)

//go:embed guides/guide.md
var guideResourceText string

// Keep migration examples out of the installed skill. Append them only
// to the guide that clients explicitly request through resources/read.
//
//go:embed guides/migration.md
var migrationResourceText string

//go:embed guides/script-api.md
var scriptAPIResourceText string

type mcpResource struct {
	URI         string
	Name        string
	Title       string
	Description string
	MimeType    string
	Text        string
}

var mcpResources = []mcpResource{
	{
		URI:         "droidpod://guide",
		Name:        "guide",
		Title:       "DroidPod Usage Guide",
		Description: "Workflows, navigation, selectors, image zoom/crop, direct IME fallback, lists, notification replies, connection diagnostics, and outcome recovery.",
		MimeType:    "text/markdown",
		Text:        guideResourceText + "\n" + migrationResourceText,
	},
	{
		URI:         "droidpod://script-api",
		Name:        "script-api",
		Title:       "DroidPod Script API Reference",
		Description: "Complete phone_script API including globals, signatures, defaults, return shapes, catchable vs fatal errors, approval flow, and examples.",
		MimeType:    "text/markdown",
		Text:        scriptAPIResourceText,
	},
}

func mcpResourceURIs() []string {
	out := make([]string, 0, len(mcpResources))
	for _, r := range mcpResources {
		out = append(out, r.URI)
	}
	return out
}

func mcpResourceList() []map[string]any {
	out := make([]map[string]any, 0, len(mcpResources))
	for _, r := range mcpResources {
		out = append(out, map[string]any{
			"uri":         r.URI,
			"name":        r.Name,
			"title":       r.Title,
			"description": r.Description,
			"mimeType":    r.MimeType,
		})
	}
	return out
}

func readMCPResource(id any, params map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	uri, ok := params["uri"].(string)
	if !ok || uri == "" {
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32602, "message": "Invalid params: uri must be a non-empty string"},
		}
	}
	for _, r := range mcpResources {
		if r.URI == uri {
			if hasCaller {
				log.Printf("[MCP] resources/read %s (client=%s)", r.URI, caller.ClientID)
			} else {
				log.Printf("[MCP] resources/read %s", r.URI)
			}
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"result": map[string]any{
					"contents": []map[string]any{{
						"uri":      r.URI,
						"mimeType": r.MimeType,
						"text":     r.Text,
					}},
				},
			}
		}
	}
	// Never log caller-chosen URI strings verbatim.
	if hasCaller {
		log.Printf("[MCP] resources/read (unknown) (client=%s)", caller.ClientID)
	} else {
		log.Printf("[MCP] resources/read (unknown)")
	}
	return map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"error":   map[string]any{"code": -32002, "message": "Resource not found"},
	}
}
