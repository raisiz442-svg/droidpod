package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func TestPhoneTypeRejectsTopLevelSelectorsAndConflicts(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	cases := []struct {
		name    string
		args    map[string]any
		wantSub string
	}{
		{"top-level res_id", map[string]any{"text": "Hello", "res_id": "second"}, "target"},
		{"top-level hint", map[string]any{"text": "Hello", "hint": "Email"}, "target"},
		{"top-level within", map[string]any{"text": "Hello", "within": "#form"}, "target"},
		{"unknown key", map[string]any{"text": "Hello", "bogus": true}, "bogus"},
		{"node_id and target", map[string]any{"text": "Hello", "node_id": 1001, "target": map[string]any{"res_id": "q"}}, "not both"},
		{"unknown key inside target", map[string]any{"text": "Hello", "target": map[string]any{"text": "Email", "resId": "email"}}, "resId"},
		{"empty target", map[string]any{"text": "Hello", "target": map[string]any{}}, "target needs a key"},
		{"non-int node_id", map[string]any{"text": "Hello", "node_id": "1001"}, "node_id must be an integer"},
		{"null node_id", map[string]any{"text": "Hello", "node_id": nil, "submit": true}, "node_id must be an integer"},
		{"null target", map[string]any{"text": "Hello", "target": nil}, "target must be a selector object"},
		{"null text with submit", map[string]any{"text": nil, "submit": true}, "text must be a string"},
		{"non-string text", map[string]any{"text": 1234}, "text must be a string"},
		{"neither text nor submit", map[string]any{"node_id": 1001}, "text is required"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			text, isErr := callTool(t, app, context.Background(), "phone_type", tc.args)
			m := decode(t, text)
			if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
				t.Fatalf("got isErr=%v %s", isErr, text)
			}
			if !strings.Contains(m["error"].(string), tc.wantSub) {
				t.Errorf("error = %q, want substring %q", m["error"], tc.wantSub)
			}
		})
	}
	if called != 0 {
		t.Fatalf("%d invalid phone_type calls reached bridge", called)
	}
}

func TestPhoneClickAndScrollRejectConflictsAndUnknownArgs(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	clickBad := []map[string]any{
		{},
		{"unknown_key": 1},
		{"node_id": 1001, "text": "OK"},
		{"node_id": 1001, "x": 10, "y": 20},
		{"text": "OK", "x": 10, "y": 20},
		{"x": 10},
		{"within": "#list"},
		{"index": 0},
		{"text": "OK", "coord_space": "screenshot"},
		{"text": "OK", "screenshot_id": "abc"},
		{"x": 10, "y": 20, "screenshot_id": "abc"},
		{"text": "OK", "within": map[string]any{"text": "Row", "bogus": 1}},
		{"text": "OK", "within": nil},
		{"node_id": 1001.5},
	}
	for i, args := range clickBad {
		text, isErr := callTool(t, app, context.Background(), "phone_click", args)
		m := decode(t, text)
		if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
			t.Errorf("click case %d (%v): got isErr=%v %s", i, args, isErr, text)
		}
	}

	scrollBad := []map[string]any{
		{"unknown": true},
		{"direction": "sideways"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "direction": "down"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "node_id": 1001},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "until_text": "End"},
		{"x1": 10, "y1": 20, "x2": 30},
		{"direction": "down", "duration_ms": 500},
		{"direction": "down", "coord_space": "screenshot"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "screenshot_id": "s1"},
	}
	for i, args := range scrollBad {
		text, isErr := callTool(t, app, context.Background(), "phone_scroll", args)
		m := decode(t, text)
		if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
			t.Errorf("scroll case %d (%v): got isErr=%v %s", i, args, isErr, text)
		}
	}

	// Non-object arguments in tools/call are rejected cleanly.
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_click", "arguments": "not-an-object"},
	})
	res := resp["result"].(map[string]any)
	if res["isError"] != true {
		t.Fatalf("non-object arguments should error: %v", resp)
	}

	if called != 0 {
		t.Fatalf("%d invalid calls reached bridge", called)
	}
}

func TestOtherToolsRejectUnknownArgs(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	cases := []struct {
		tool string
		args map[string]any
	}{
		{"phone_status", map[string]any{"extra": 1}},
		{"phone_get_tree", map[string]any{"format": "xml"}},
		{"phone_get_tree", map[string]any{"extra": 1}},
		{"phone_screenshot", map[string]any{"extra": 1}},
		{"phone_screenshot", map[string]any{"save_to_gallery": true}},
		{"phone_files", map[string]any{"action": "copy", "source": "file_example", "destination": "gallery", "extra": 1}},
		{"phone_files", map[string]any{"action": "move", "source": "file_example", "destination": "gallery"}},
		{"phone_files", map[string]any{"source": "file_example", "destination": "gallery"}},
		{"phone_files", map[string]any{"action": "copy", "source": "", "destination": "gallery"}},
		{"phone_files", map[string]any{"action": "copy", "source": "   ", "destination": "gallery"}},
		{"phone_files", map[string]any{"action": "copy", "source": 42, "destination": "gallery"}},
		{"phone_files", map[string]any{"action": "copy", "destination": "gallery"}},
		{"phone_files", map[string]any{"action": "copy", "source": "file_example", "destination": "documents"}},
		{"phone_files", map[string]any{"action": "copy", "source": "file_example", "destination": "/sdcard/Download"}},
		{"phone_files", map[string]any{"action": "copy", "source": "file_example", "destination": 1}},
		{"phone_files", map[string]any{"action": "copy", "source": "file_example"}},
		{"phone_files", map[string]any{"action": "copy"}},
		{"phone_screenshot", map[string]any{"crop": map[string]any{"x": 0, "y": 0, "width": 10, "height": 10, "extra": 1}}},
		{"phone_screenshot", map[string]any{"center_x": 10, "center_y": 10, "zoom": 2, "crop": map[string]any{"x": 0, "y": 0, "width": 10, "height": 10}}},
		{"phone_wait", map[string]any{"within": "#box"}},
		{"phone_wait", map[string]any{"text": "OK", "extra": 1}},
		{"phone_click", map[string]any{"text": "OK", "long_click": true, "double_click": true}},
		{"phone_drag", map[string]any{"from_node_id": 1, "to_node_id": 2, "extra": 1}},
		{"phone_drag", map[string]any{"from_node_id": 1, "x1": 10, "y1": 20, "to_node_id": 2}},
		{"phone_pinch", map[string]any{"scale": 1.0}},
		{"phone_pinch", map[string]any{"scale": 2.0, "node_id": 1, "center_x": 10, "center_y": 20}},
		{"phone_key", map[string]any{"key": "select_all", "repeat": 2}},
		{"phone_key", map[string]any{"key": "enter", "extra": 1}},
		{"phone_clipboard", map[string]any{"action": "read", "text": "no"}},
		{"phone_clipboard", map[string]any{"action": "write"}},
		{"phone_clipboard", map[string]any{"action": "write", "text": 42}},
		{"phone_clipboard", map[string]any{"action": "paste"}},
		{"phone_global_action", map[string]any{"action": "reboot"}},
		{"phone_open_app", map[string]any{"package": "com.android.chrome"}},
		{"phone_open_app", map[string]any{"app": "Maps", "timeout_ms": "long"}},
		{"phone_open_app", map[string]any{"app": "Maps", "timeout_ms": -1}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "extra": true}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "wait_package": " "}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "wait_package": 1}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "timeout_ms": 5000}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "wait_package": "com.example", "timeout_ms": -1}},
		{"phone_release", map[string]any{"force": true}},
		{"phone_notifications", map[string]any{"package": "com.whatsapp"}},
		{"phone_reply_notification", map[string]any{"key": "k", "message": "hi"}},
		{"phone_read_list", map[string]any{"direction": "left"}},
		{"phone_read_list", map[string]any{"group_selector": map[string]any{"text": "Today", "extra": 1}}},
		{"phone_script", map[string]any{"code": "return 1;", "extra": 1}},
		{"phone_run_script", map[string]any{"name": "job", "extra": 1}},
		{"phone_scripts", map[string]any{"action": "list", "code": "return 1;"}},
	}
	for _, tc := range cases {
		text, isErr := callTool(t, app, context.Background(), tc.tool, tc.args)
		m := decode(t, text)
		if !isErr || m["error_code"] != "invalid_args" {
			t.Errorf("%s %v: got isErr=%v %s", tc.tool, tc.args, isErr, text)
		}
	}
	if called != 0 {
		t.Fatalf("%d invalid calls reached bridge", called)
	}
}

func TestScriptErgonomicsAndValidationParity(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{
				"format": "json", "package": "com.example", "node_count": 1, "truncated": false,
				"nodes": []any{map[string]any{"node_id": 2001, "class": "Button", "text": "Go"}},
			}}
		case "find":
			if req.Params["text"] == "Missing" {
				return map[string]any{"package": "com.example", "count": 0, "matches": []any{}}
			}
		case "wait":
			if req.Params["text"] == "Never" {
				return map[string]any{"matched": false, "budget_exhausted": true, "waited_ms": 10}
			}
		}
		return nil
	})

	// 1. Object-form type() works instead of stringifying "[object Object]".
	out := runTestScript(t, app, fullCaller, `
		type({text: "hello", target: {res_id: "search"}, submit: true});
		type({node_id: 2001, submit: true});
		globalAction("back", {return_tree: false});
		var f = find("Total", {within: "#summary", max: 10});
		var sc = read();
		var st = status();
		return {node_id: sc.nodes[0].node_id, has_format: ("format" in sc), has_scripts: !!st.scripts, found: f.count};
	`, nil)
	if out["ok"] != true {
		t.Fatalf("ergonomic script failed: %v", out)
	}
	res := out["result"].(map[string]any)
	if res["node_id"] != float64(2001) || res["has_format"] != false || res["has_scripts"] != true || res["found"] != float64(1) {
		t.Fatalf("unexpected result: %v", res)
	}
	b.mu.Lock()
	params := append([]map[string]any(nil), b.params...)
	actions := append([]string(nil), b.actions...)
	b.mu.Unlock()
	if strings.Join(actions, ",") != "type,type,global_action,find,get_tree,status" {
		t.Fatalf("actions = %v", actions)
	}
	if params[0]["text"] != "hello" || params[0]["submit"] != true {
		t.Errorf("type(opts) sent %v", params[0])
	}
	if params[1]["node_id"] != float64(2001) || params[1]["text"] != nil {
		t.Errorf("type({node_id, submit}) sent %v", params[1])
	}
	if params[2]["action"] != "back" || params[2]["return_tree"] != false {
		t.Errorf("globalAction(name, opts) sent %v", params[2])
	}
	if params[3]["text"] != "Total" || params[3]["within"] != "#summary" || params[3]["max"] != float64(10) {
		t.Errorf("find(sel, opts) sent %v", params[3])
	}

	// 2. Misplaced selector keys in script type() and non-object opts are caught as invalid_args.
	beforeCalls := len(b.list())
	out = runTestScript(t, app, fullCaller, `
		var errs = {};
		function cap(k, fn) { try { fn(); errs[k] = "ok"; } catch (e) { errs[k] = e.code + ":" + e.message; } }
		cap("type_res_id", function() { type("Hello", {res_id: "second"}); });
		cap("type_both_text", function() { type("a", {text: "b"}); });
		cap("type_dup_objs", function() { type({text: "A", node_id: 1001}, {text: "B", node_id: 1002}); });
		cap("type_obj_conflict", function() { type({text: "A", node_id: 1001}, {target: {text: "Search"}}); });
		cap("type_number", function() { type(123); });
		cap("type_bool", function() { type(false); });
		cap("type_undef_node_id", function() { type("Alice", {node_id: undefined, submit: true}); });
		cap("type_undef_text", function() { type({text: undefined, submit: true}); });
		cap("type_undef_nested", function() { type("Alice", {target: {text: "To", within: undefined}}); });
		cap("scroll_undef_coord", function() { scroll({x1: undefined, y1: 0, x2: 10, y2: 10}); });
		cap("click_conflict", function() { click(2001, {text: "Go"}); });
		cap("click_dup_text", function() { click("A", {text: "B"}); });
		cap("click_dup_node_id", function() { click({node_id: 2001}, {node_id: 2002}); });
		cap("find_number", function() { find(2001); });
		cap("read_non_obj", function() { read("json"); });
		cap("notif_non_obj", function() { notifications("com.whatsapp"); });
		cap("readfield_unknown_opt", function() { readField("Total", {field: "text"}); });
		cap("readfield_proto_opt", function() { readField("Total", {constructor: 1}); });
		return errs;
	`, nil)
	if out["ok"] != true {
		t.Fatalf("validation script failed: %v", out)
	}
	errs := out["result"].(map[string]any)
	for k, v := range errs {
		s, _ := v.(string)
		if !strings.HasPrefix(s, "invalid_args:") {
			t.Errorf("%s = %q, want invalid_args", k, s)
		}
	}
	if !strings.Contains(errs["type_res_id"].(string), "target") {
		t.Errorf("type_res_id should hint target: %q", errs["type_res_id"])
	}
	if len(b.list()) != beforeCalls {
		t.Errorf("invalid script calls reached phone bridge: %v", b.list()[beforeCalls:])
	}

	// 3. readField throws no_match (unified with other tools), and wait_timeout carries a hint.
	out = runTestScript(t, app, fullCaller, `
		var codes = {};
		try { readField("Missing"); } catch (e) { codes.rf = e.code; }
		try { wait("Never", {timeout_ms: 10}); } catch (e) { codes.wait = e.code; codes.waitHint = !!e.hint; }
		return codes;
	`, nil)
	if out["ok"] != true {
		t.Fatalf("codes script failed: %v", out)
	}
	codes := out["result"].(map[string]any)
	if codes["rf"] != "no_match" || codes["wait"] != "wait_timeout" || codes["waitHint"] != true {
		t.Errorf("unexpected error conventions: %v", codes)
	}
}

func TestMCPResourcesListReadAndErrors(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")

	// Clients can discover resources without receiving upgrade instructions.
	initResp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize"})
	initRes := initResp["result"].(map[string]any)
	caps := initRes["capabilities"].(map[string]any)
	if _, ok := caps["resources"].(map[string]any); !ok {
		t.Fatalf("initialize missing resources capability: %v", caps)
	}
	if inst := initRes["instructions"].(string); strings.Contains(inst, "droidpod://") || strings.Contains(inst, "Omit unused options") {
		t.Errorf("initialize should only contain basic usage: %s", inst)
	}
	for _, method := range []string{"initialize", "tools/list", "resources/list"} {
		resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": method})
		raw, err := json.Marshal(resp)
		if err != nil || strings.Contains(strings.ToLower(string(raw)), "migration") {
			t.Errorf("%s should not advertise migration advice (marshal error %v)", method, err)
		}
	}
	if strings.Contains(guideResourceText, "## Input migration") {
		t.Error("the installed skill should not include the migration appendix")
	}

	// resources/list returns guide and script-api for both read-only and full callers.
	for _, caller := range []rpcCaller{readCaller, fullCaller} {
		ctx := withCaller(context.Background(), caller)
		listResp := app.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 2, "method": "resources/list"})
		list := listResp["result"].(map[string]any)["resources"].([]map[string]any)
		if len(list) != 2 {
			t.Fatalf("caller %s: got %d resources, want 2", caller.Scope, len(list))
		}
		for _, r := range list {
			uri := r["uri"].(string)
			readResp := app.handleRPC(ctx, map[string]any{
				"jsonrpc": "2.0", "id": 3, "method": "resources/read",
				"params": map[string]any{"uri": uri},
			})
			contents := readResp["result"].(map[string]any)["contents"].([]map[string]any)
			if len(contents) != 1 || contents[0]["uri"] != uri || contents[0]["mimeType"] != "text/markdown" {
				t.Fatalf("read %s unexpected contents: %v", uri, readResp)
			}
			body := contents[0]["text"].(string)
			if uri == "droidpod://guide" {
				checkConnectionHelp(t, uri, body)
			}
			if !strings.Contains(body, "migration") || !strings.Contains(body, "undefined") ||
				!strings.Contains(body, "timeout_ms") {
				t.Errorf("%s must explain input migration on request", uri)
			}
		}
	}

	// resources/templates/list returns empty list cleanly.
	tmplResp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 4, "method": "resources/templates/list"})
	if tmpls, ok := tmplResp["result"].(map[string]any)["resourceTemplates"].([]map[string]any); !ok || len(tmpls) != 0 {
		t.Fatalf("unexpected resourceTemplates: %v", tmplResp)
	}

	// Invalid / unknown URIs return proper JSON-RPC errors.
	missingURI := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 5, "method": "resources/read", "params": map[string]any{}})
	if missingURI["error"].(map[string]any)["code"] != -32602 {
		t.Errorf("missing uri = %v, want -32602", missingURI)
	}
	unknownURI := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 6, "method": "resources/read", "params": map[string]any{"uri": "droidpod://nope"}})
	if unknownURI["error"].(map[string]any)["code"] != -32002 {
		t.Errorf("unknown uri = %v, want -32002", unknownURI)
	}

	// phone_status, script status(), and key error hints also surface resource URIs for API-only callers.
	bridgeApp, _ := newScriptApp(t, nil)
	stText, stErr := callTool(t, bridgeApp, withCaller(context.Background(), fullCaller), "phone_status", nil)
	if stErr {
		t.Fatalf("phone_status failed: %s", stText)
	}
	stRes, _ := decode(t, stText)["resources"].([]any)
	if len(stRes) != 2 || stRes[0] != "droidpod://guide" || stRes[1] != "droidpod://script-api" {
		t.Errorf("phone_status resources = %v", stRes)
	}
	scriptSt := runTestScript(t, bridgeApp, fullCaller, `return status().resources;`, nil)
	if r, _ := scriptSt["result"].([]any); len(r) != 2 || r[0] != "droidpod://guide" || r[1] != "droidpod://script-api" {
		t.Errorf("script status().resources = %v", scriptSt)
	}
	for code, want := range map[string]string{
		"invalid_args":        "tools/list",
		"script_error":        "droidpod://script-api",
		"script_syntax_error": "droidpod://script-api",
	} {
		if h := errorHints[code]; !strings.Contains(h, want) {
			t.Errorf("errorHints[%s] = %q, want %q", code, h, want)
		}
	}
}

func TestReviewRegressions(t *testing.T) {
	// H1: Legacy saved script reading read().nodes[].id must fail with invalid_args
	// instead of silently typing into the currently focused field.
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			return map[string]any{"screen": map[string]any{
				"format": "json", "package": "com.example", "node_count": 1, "truncated": false,
				"nodes": []any{map[string]any{"node_id": 3001, "class": "EditText", "res_id": "recipient"}},
			}}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		var field = read().nodes.filter(function (n) { return n.res_id === "recipient"; })[0];
		type("Alice", {node_id: field.id, submit: true});
	`, nil)
	if out["ok"] != false || out["outcome"] != outcomeNotSent || out["error_code"] != "invalid_args" {
		t.Fatalf("legacy field.id script should fail not_sent/invalid_args, got %v", out)
	}
	if !strings.Contains(out["error"].(string), "node_id") {
		t.Errorf("expected node_id guidance, got %q", out["error"])
	}
	for _, act := range b.list() {
		if act == "type" {
			t.Fatalf("legacy field.id script must never send type RPC; actions=%v", b.list())
		}
	}

	// Optional non-target options with undefined (e.g. args.limit / args.timeout)
	// remain allowed and fall back to defaults.
	optOut := runTestScript(t, app, fullCaller, `
		var sc = read({max_nodes: args.limit, settle: args.settle});
		var w = wait("Done", {timeout_ms: args.timeout});
		return {nodes: sc.nodes.length, matched: w.matched};
	`, nil)
	if optOut["ok"] != true {
		t.Fatalf("optional undefined args should be allowed, got %v", optOut)
	}

	// H2: A script that already sent an input before failing with invalid_args
	// must NOT tell the agent "Nothing was sent."
	text, isErr := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_script", map[string]any{
		"code": `click("Send"); read("json");`,
	})
	m := decode(t, text)
	if !isErr || m["outcome"] != outcomeSent || m["error_code"] != "invalid_args" || m["failed_call"] != "read" {
		t.Fatalf("partial script failure got isErr=%v %s", isErr, text)
	}
	hint, _ := m["hint"].(string)
	if strings.Contains(hint, "Nothing was sent") || !strings.Contains(hint, "Earlier inputs") {
		t.Errorf("partial script failure hint must warn about earlier inputs, got %q", hint)
	}
	// addHint also rewrites any "Nothing was sent." prefix when outcome is sent.
	m2 := map[string]any{"outcome": outcomeSent, "error_code": "bridge_unreachable"}
	addHint(m2, "bridge_unreachable")
	if h2, _ := m2["hint"].(string); strings.Contains(h2, "Nothing was sent") || !strings.Contains(h2, "Earlier inputs") {
		t.Errorf("addHint on outcome=sent got %q", h2)
	}

	// M1: status().screen_lease uses JSON field names both inside JS and when returned.
	leaseOut := runTestScript(t, app, fullCaller, `
		var sl = status().screen_lease;
		return {mine: sl.mine, in_flight: sl.in_flight, tool: sl.active_tool, raw: sl};
	`, nil)
	if leaseOut["ok"] != true {
		t.Fatalf("status().screen_lease script failed: %v", leaseOut)
	}
	lr := leaseOut["result"].(map[string]any)
	raw, _ := lr["raw"].(map[string]any)
	if lr["mine"] != true || lr["in_flight"] != true || lr["tool"] != "phone_script" ||
		raw["mine"] != true || raw["in_flight"] != true || raw["active_tool"] != "phone_script" {
		t.Fatalf("status().screen_lease mismatch: %v", lr)
	}

	// L1: Read-only token calling mutating phone_scripts with invalid args gets
	// insufficient_scope before invalid_args.
	for _, args := range []map[string]any{
		{"action": "save", "code": 123},
		{"action": "delete", "extra": 1},
	} {
		respText, respErr := callTool(t, app, withCaller(context.Background(), readCaller), "phone_scripts", args)
		rm := decode(t, respText)
		if !respErr || rm["error_code"] != "insufficient_scope" {
			t.Errorf("read-only phone_scripts %v got isErr=%v %s, want insufficient_scope", args, respErr, respText)
		}
	}
}

func TestClickTargetAliasAndBooleanSelectorFilters(t *testing.T) {
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		if req.Action == "wait" {
			return map[string]any{"matched": true, "waited_ms": 5}
		}
		return map[string]any{"outcome": outcomeSent}
	})

	// Valid calls that must reach the bridge with false preserved distinctly from omission.
	valid := []struct {
		tool string
		args map[string]any
	}{
		{"phone_click", map[string]any{"target": map[string]any{"text": "Weather", "editable": false, "clickable": true, "within": map[string]any{"res_id": "list", "clickable": false}, "index": 0}, "long_click": true}},
		{"phone_click", map[string]any{"target": "Submit", "return_tree": false}},
		{"phone_click", map[string]any{"text": "Weather", "editable": false, "clickable": true}},
		{"phone_click", map[string]any{"editable": true, "index": 0}},
		{"phone_click", map[string]any{"clickable": false, "text": "Plain"}},
		{"phone_wait", map[string]any{"text": "Install", "clickable": true, "timeout_ms": 100}},
		{"phone_wait", map[string]any{"text": "Install", "clickable": false, "timeout_ms": 100}},
		{"phone_wait", map[string]any{"res_id": "search", "editable": false, "timeout_ms": 100}},
		{"phone_wait", map[string]any{"editable": true, "timeout_ms": 100}},
		{"phone_type", map[string]any{"text": "hi", "target": map[string]any{"editable": true, "clickable": true}}},
		{"phone_drag", map[string]any{"from": map[string]any{"text": "A", "clickable": true}, "to": map[string]any{"text": "B", "editable": false}}},
		{"phone_read_list", map[string]any{"within": map[string]any{"class": "RecyclerView", "editable": false}, "group_selector": map[string]any{"class": "TextView", "clickable": false}}},
	}
	for i, tc := range valid {
		text, isErr := callTool(t, app, context.Background(), tc.tool, tc.args)
		if isErr {
			t.Fatalf("valid case %d (%s %v) failed: %s", i, tc.tool, tc.args, text)
		}
	}
	if len(seen) != len(valid) {
		t.Fatalf("got %d bridge calls, want %d", len(seen), len(valid))
	}
	// Verify false values were forwarded intact (not dropped as falsy).
	if target := seen[0].Params["target"].(map[string]any); target["editable"] != false || target["clickable"] != true {
		t.Errorf("phone_click target booleans = %v", target)
	}
	if seen[2].Params["editable"] != false || seen[2].Params["clickable"] != true {
		t.Errorf("phone_click top-level booleans = %v", seen[2].Params)
	}
	if seen[6].Params["clickable"] != false {
		t.Errorf("phone_wait clickable:false = %v", seen[6].Params)
	}
	if seen[7].Params["editable"] != false {
		t.Errorf("phone_wait editable:false = %v", seen[7].Params)
	}

	// Invalid / mixed / conflicting calls must be rejected before reaching the bridge.
	beforeBad := len(seen)
	invalid := []struct {
		tool    string
		args    map[string]any
		wantSub string
	}{
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "text": "OK"}, "mix target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "within": "#list"}, "mix target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "index": 0}, "mix target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "editable": false}, "mix target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "clickable": true}, "mix target"},
		{"phone_click", map[string]any{"target": "OK", "text": "OK"}, "mix target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "node_id": 1001}, "only one target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "x": 10, "y": 20}, "only one target"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK"}, "coord_space": "screenshot"}, "x and y only"},
		{"phone_click", map[string]any{"target": nil}, "selector object"},
		{"phone_click", map[string]any{"target": "   "}, "blank"},
		{"phone_click", map[string]any{"target": map[string]any{}}, "target needs a key"},
		{"phone_click", map[string]any{"target": map[string]any{"within": "#list"}}, "target needs a key"},
		{"phone_click", map[string]any{"target": 123}, "selector object"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK", "long_click": true}}, "long_click"},
		{"phone_click", map[string]any{"node_id": 1001, "clickable": true}, "only one target"},
		{"phone_click", map[string]any{"node_id": 1001, "editable": false}, "only one target"},
		{"phone_click", map[string]any{"text": "OK", "editable": nil}, "editable must be a boolean"},
		{"phone_click", map[string]any{"text": "OK", "clickable": "true"}, "clickable must be a boolean"},
		{"phone_click", map[string]any{"target": map[string]any{"text": "OK", "editable": "false"}}, "editable must be a boolean"},
		{"phone_click", map[string]any{"text": "OK", "within": map[string]any{"clickable": nil}}, "clickable must be a boolean"},
		{"phone_wait", map[string]any{"text": "OK", "editable": nil}, "editable must be a boolean"},
		{"phone_wait", map[string]any{"text": "OK", "clickable": 1}, "clickable must be a boolean"},
		{"phone_type", map[string]any{"text": "hi", "editable": true}, "target"},
		{"phone_type", map[string]any{"text": "hi", "clickable": false}, "target"},
		{"phone_type", map[string]any{"text": "hi", "target": map[string]any{"text": "Search", "editable": false}}, "editable:false"},
	}
	for i, tc := range invalid {
		text, isErr := callTool(t, app, context.Background(), tc.tool, tc.args)
		m := decode(t, text)
		if !isErr || m["error_code"] != "invalid_args" {
			t.Errorf("invalid case %d (%s %v): got isErr=%v %s", i, tc.tool, tc.args, isErr, text)
			continue
		}
		if errStr, _ := m["error"].(string); !strings.Contains(errStr, tc.wantSub) {
			t.Errorf("invalid case %d (%s): error = %q, want %q", i, tc.tool, errStr, tc.wantSub)
		}
	}
	if len(seen) != beforeBad {
		t.Fatalf("%d invalid calls reached bridge", len(seen)-beforeBad)
	}
}
