package httpapi

import (
	"context"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// memberJob waits for one member's generated job to reach a terminal state and returns its view.
func memberJob(t *testing.T, env *householdEnv, token, id string) generatedJobView {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		var view generatedJobView
		if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", "/api/app-drafts/"+id, token, "", 200)), &view); err != nil {
			t.Fatalf("job %s: %v", id, err)
		}
		switch view.Status {
		case "ready":
			return view
		case "failed", "interrupted", "cancelled":
			t.Fatalf("job %s ended %s (%s)", id, view.Status, view.Error)
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("job %s did not finish", id)
	return generatedJobView{}
}

// memberSession opens the data session of one member's generated application.
func memberSession(t *testing.T, env *householdEnv, token, app string) string {
	t.Helper()
	var issued struct {
		AppToken string
	}
	raw := apiRequest(t, env, "POST", "/api/generated-apps/"+app+"/session", token, "", 200)
	if err := json.Unmarshal([]byte(raw), &issued); err != nil || issued.AppToken == "" {
		t.Fatalf("application session %q: %v", raw, err)
	}
	return issued.AppToken
}

// TestHouseholdGeneratedAppsStayInsideMember follows the real page path of an installed
// generated application: the page calls its data route with the short-lived application token
// only, never with the account session. Two accounts use the same appId, so only the signature
// that selected the space can keep their data apart.
func TestHouseholdGeneratedAppsStayInsideMember(t *testing.T) {
	bundles := map[string]string{}
	for _, member := range []string{"alice", "bob"} {
		raw, err := json.Marshal(map[string]string{
			"index.html": `<h1>` + member + ` reading log</h1><link rel="stylesheet" href="./app.css"><script src="./app.js"></script>`,
			"app.css":    `body{font-family:sans-serif}`,
			"app.js":     `window.addEventListener('message',function(e){if(e.data==='abu-generated-v1'&&e.ports.length===1){e.ports[0].onmessage=function(m){document.title=JSON.parse(m.data).mode};e.ports[0].start();e.ports[0].postMessage(JSON.stringify(['read']))}});/* ` + member + ` */`,
		})
		if err != nil {
			t.Fatal(err)
		}
		bundles[member] = string(raw)
	}
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(_ context.Context, messages []model.Message) (string, error) {
		last := messages[len(messages)-1].Content
		for member, bundle := range bundles {
			if strings.Contains(strings.ToLower(last), member) {
				return bundle, nil
			}
		}
		return "", nil
	}), "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")

	const appID = `gen-reader`
	documents := map[string]string{
		"alice": `{"mutationId":"m1","baseRevision":0,"document":{"owner":"alice","records":[{"title":"Alice book"}]}}`,
		"bob":   `{"mutationId":"m1","baseRevision":0,"document":{"owner":"bob","records":[{"title":"Bob book"}]}}`,
	}
	var aliceToken, bobToken string
	for _, member := range []struct{ name, token, title string }{{"alice", alice, "Alice 阅读记录"}, {"bob", bob, "Bob 阅读记录"}} {
		body, err := json.Marshal(map[string]any{
			"id": "draft", "botId": "abu", "appId": appID, "name": member.name + " 阅读记录",
			"request": member.title, "baseVersion": 0,
		})
		if err != nil {
			t.Fatal(err)
		}
		apiRequest(t, env, "POST", "/api/app-drafts", member.token, string(body), 201)
		job := memberJob(t, env, member.token, "draft")
		if job.Manifest == nil || job.Hash == "" {
			t.Fatalf("%s draft has no verified resources: %+v", member.name, job)
		}
		publish, err := json.Marshal(genPublicationInput{job.Hash, 0, 0})
		if err != nil {
			t.Fatal(err)
		}
		apiRequest(t, env, "POST", "/api/app-drafts/draft/publish", member.token, string(publish), 200)
		session := memberSession(t, env, member.token, appID)
		apiRequest(t, env, "PUT", "/api/generated-apps/"+appID+"/data", session, documents[member.name], 200)
		if member.name == "alice" {
			aliceToken = session
		} else {
			bobToken = session
		}
		// The catalog and resources stay inside the member's own space.
		catalog := apiRequest(t, env, "GET", "/api/generated-apps", member.token, "", 200)
		if !strings.Contains(catalog, member.name+" 阅读记录") {
			t.Fatalf("%s catalog lost the own app: %s", member.name, catalog)
		}
		other := "bob"
		if member.name == "bob" {
			other = "alice"
		}
		if strings.Contains(catalog, other+" 阅读记录") {
			t.Fatalf("%s catalog leaked another member: %s", member.name, catalog)
		}
		asset := apiRequest(t, env, "GET", "/api/generated-apps/"+appID+"/versions/1/assets/app.js", member.token, "", 200)
		if !strings.Contains(asset, member.name) || strings.Contains(asset, other) {
			t.Fatalf("%s asset crossed members", member.name)
		}
	}

	// The page reads and writes with its own token only, so both accounts must still be served
	// with their own data and their own revision.
	dataPath := "/api/generated-apps/" + appID + "/data"
	for _, tc := range []struct{ name, token, own, other string }{
		{"alice", aliceToken, `"owner":"alice"`, `"owner":"bob"`},
		{"bob", bobToken, `"owner":"bob"`, `"owner":"alice"`},
	} {
		got := apiRequest(t, env, "GET", dataPath, tc.token, "", 200)
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("%s data crossed accounts: %s", tc.name, got)
		}
		if !strings.Contains(got, `"revision":1`) {
			t.Fatalf("%s data revision: %s", tc.name, got)
		}
	}
	// A token of one account cannot address another application id, and a token that no space
	// signed is refused.
	apiRequest(t, env, "GET", "/api/generated-apps/gen-other/data", aliceToken, "", 403)
	apiRequest(t, env, "GET", dataPath, aliceToken+"x", "", 401)

	apiRequest(t, env, "POST", "/api/app-drafts", alice,
		`{"id":"failed","botId":"abu","appId":"gen-reader","name":"Reading","request":"Return an invalid fixture","baseVersion":1}`, 201)
	deadline := time.Now().Add(2 * time.Second)
	for {
		body := apiRequest(t, env, "GET", "/api/app-drafts/failed", alice, "", 200)
		if strings.Contains(body, `"error":"invalid_generated_output"`) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("expected a failed Alice draft: %s", body)
		}
		time.Sleep(5 * time.Millisecond)
	}
	apiRequest(t, env, "GET", "/api/app-drafts/failed/repair", bob, "", 404)
	apiRequest(t, env, "POST", "/api/app-drafts/failed/repair", bob, `{"id":"repair"}`, 404)
	apiRequest(t, env, "GET", "/api/app-drafts/repair", alice, "", 404)
	apiRequest(t, env, "GET", "/api/app-drafts/repair", bob, "", 404)

	// The stored snapshots prove where every record went.
	for _, member := range []struct{ name, own, other string }{
		{"alice", `"owner":"alice"`, `"owner":"bob"`},
		{"bob", `"owner":"bob"`, `"owner":"alice"`},
	} {
		db, err := connectRows(filepath.Join(env.dir, "household", member.name, "generated.json.sqlite"))
		if err != nil {
			t.Fatal(err)
		}
		var raw []byte
		err = db.QueryRow("SELECT doc FROM gen_apps WHERE id=?", appID).Scan(&raw)
		db.Close()
		if err != nil {
			t.Fatalf("%s generated snapshot: %v", member.name, err)
		}
		if !strings.Contains(string(raw), member.own) || strings.Contains(string(raw), member.other) {
			t.Fatalf("%s snapshot crossed accounts", member.name)
		}
	}
}
