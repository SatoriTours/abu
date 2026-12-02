package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestGeneratedHistoricalJobsDoNotBlockSubmission(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "generated.json")
	state := genState{Apps: []genApp{}, Jobs: []genJob{}}
	for i := 0; i < genMaxJobs; i++ {
		state.Jobs = append(state.Jobs, genJob{ID: fmt.Sprintf("old%d", i), BotID: "abu", AppID: "gen-long", Kind: "draft", Name: "Long", Request: "build", Status: "failed", Error: "model_failed"})
	}
	raw, e := json.Marshal(state)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, append(raw, '\n'), 0600); e != nil {
		t.Fatal(e)
	}
	g := NewGenerated(path, testToken, nil)
	api, e := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "invalid", nil }), time.Second, time.Second, nil, g)
	if e != nil {
		t.Fatal(e)
	}
	defer stopTaskAPI(t, api)
	body := `{"id":"next","botId":"abu","appId":"gen-long","name":"Long","request":"build","baseVersion":0}`
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	if v := generatedCall(t, g, "POST", "/api/app-drafts", testToken, strings.Replace(body, "next", "old0", 1), 200); !strings.Contains(v, "model_failed") {
		t.Fatal(v)
	}
	var latest struct{ Jobs []genSummary }
	if e := json.Unmarshal([]byte(generatedCall(t, g, "GET", "/api/app-drafts", testToken, "", 200)), &latest); e != nil {
		t.Fatal(e)
	}
	if len(latest.Jobs) != genMaxJobs || latest.Jobs[0].ID != "old1" {
		t.Fatal("bad newest page")
	}
	if v := generatedCall(t, g, "GET", "/api/app-drafts?before=old1", testToken, "", 200); !strings.Contains(v, `"id":"old0"`) || strings.Contains(v, `"id":"old1"`) {
		t.Fatal(v)
	}
}

func genLegacyFixture(t *testing.T, path string) genState {
	t.Helper()
	a := genApp{ID: "gen-reader", Active: 2, Revision: 2, Versions: []string{"v1", "v2"}, Data: genData{Revision: 1, Document: json.RawMessage(`{"before":true}`), MutationID: "prior", Fingerprint: shaHex([]byte("prior"))}}
	jobs := []genJob{}
	for i, id := range a.Versions {
		b := generatedBundle{"<h1>" + id + "</h1>", "body {}", "/* " + id + " */"}
		pub := &genPublication{genPublicationInput{b.manifest(a.ID, 0).Hash, i, int64(i)}, genPublicationResult{a.ID, i + 1, int64(i + 1)}}
		jobs = append(jobs, genJob{ID: id, BotID: "abu", AppID: a.ID, Kind: "draft", Name: id, Request: "build", BaseVersion: i, Status: "ready", Bundle: &b, Publication: pub})
	}
	jobs = append(jobs, genJob{ID: "suggest", BotID: "abu", AppID: a.ID, Kind: "proposal", Request: "suggest", BaseRevision: 1, InputDocument: a.Data.Document, Status: "ready", Proposal: json.RawMessage(`{"new":true}`)})
	state := genState{[]genApp{a}, jobs}
	raw, e := json.Marshal(state)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, append(raw, '\n'), 0600); e != nil {
		t.Fatal(e)
	}
	return state
}
func genSession(t *testing.T, g *Generated, app string) string {
	t.Helper()
	raw := generatedCall(t, g, "POST", "/api/generated-apps/"+app+"/session", testToken, "", 200)
	var s struct{ AppToken string }
	if e := json.Unmarshal([]byte(raw), &s); e != nil || s.AppToken == "" {
		t.Fatal("no session")
	}
	return s.AppToken
}
func TestGeneratedMigrationAndDailyDataAreIndependentOfBundles(t *testing.T) {
	path := filepath.Join(t.TempDir(), "generated.json")
	state := genLegacyFixture(t, path)
	original, e := os.ReadFile(path)
	if e != nil {
		t.Fatal(e)
	}
	g := NewGenerated(path, testToken, nil)
	if g.broken {
		t.Fatal("valid legacy snapshot rejected")
	}
	defer g.closeDB()
	a := state.Apps[0]
	root := "/api/generated-apps/" + a.ID
	token := genSession(t, g, a.ID)
	// Migration must preserve a ready proposal as well as publication receipts.
	if v := generatedCall(t, g, "GET", "/api/app-drafts/suggest", testToken, "", 200); !strings.Contains(v, `"new":true`) {
		t.Fatal(v)
	}
	pub, _ := json.Marshal(state.Jobs[1].Publication.genPublicationInput)
	generatedCall(t, g, "POST", "/api/app-drafts/v2/publish", testToken, string(pub), 200)
	// Reject every job or app-metadata rewrite while issuing an ordinary data write.
	for _, q := range []string{
		"CREATE TEMP TRIGGER no_job_update BEFORE UPDATE ON gen_jobs BEGIN SELECT RAISE(ABORT,'rewrote historical job');END",
		"CREATE TEMP TRIGGER no_meta_update BEFORE UPDATE OF meta ON gen_apps BEGIN SELECT RAISE(ABORT,'rewrote resource metadata');END",
	} {
		if _, e := g.db.Exec(q); e != nil {
			t.Fatal(e)
		}
	}
	changes := func() int64 {
		var n int64
		if e := g.db.QueryRow("SELECT total_changes()").Scan(&n); e != nil {
			t.Fatal(e)
		}
		return n
	}
	before := changes()
	const edit = `{"mutationId":"m2","baseRevision":1,"document":{"after":true}}`
	saved := generatedCall(t, g, "PUT", root+"/data", token, edit, 200)
	if n := changes() - before; n != 1 {
		t.Fatalf("document write changed %d SQL rows", n)
	}
	if got := generatedCall(t, g, "PUT", root+"/data", token, edit, 200); got != saved || changes()-before != 1 {
		t.Fatal("receipt replay rewrote data")
	}
	if _, e := g.db.Exec("DROP TRIGGER no_meta_update"); e != nil {
		t.Fatal(e)
	}
	rollback := `{"id":"undo","expectedRevision":2,"version":1}`
	receipt := generatedCall(t, g, "PUT", root+"/active", testToken, rollback, 200)
	if got := generatedCall(t, g, "GET", root+"/data", token, "", 200); got != saved {
		t.Fatal("resource rollback changed data")
	}
	if e = g.closeDB(); e != nil {
		t.Fatal(e)
	}
	g = NewGenerated(path, testToken, nil)
	defer g.closeDB()
	token = genSession(t, g, a.ID)
	if got := generatedCall(t, g, "PUT", root+"/active", testToken, rollback, 200); got != receipt {
		t.Fatal("activation receipt lost")
	}
	if got := generatedCall(t, g, "PUT", root+"/data", token, edit, 200); got != saved {
		t.Fatal("data receipt lost")
	}
	for i := 0; i < 2; i++ {
		if got := generatedCall(t, g, "GET", fmt.Sprintf("%s/versions/%d/assets/app.js", root, i+1), testToken, "", 200); got != state.Jobs[i].Bundle[2] {
			t.Fatal("version asset changed")
		}
	}
	if _, e := g.db.Exec("CREATE TRIGGER fail_doc BEFORE UPDATE OF doc ON gen_apps BEGIN SELECT RAISE(ABORT,'disk write refused');END"); e != nil {
		t.Fatal(e)
	}
	generatedCall(t, g, "PUT", root+"/data", token, `{"mutationId":"m3","baseRevision":2,"document":{}}`, 503)
	if after, e := os.ReadFile(path); e != nil || !bytes.Equal(after, original) {
		t.Fatal("legacy bytes changed")
	}
	if e = g.closeDB(); e != nil {
		t.Fatal(e)
	}
	last := NewGenerated(path, testToken, nil)
	defer last.closeDB()
	if got := generatedCall(t, last, "GET", root+"/data", genSession(t, last, a.ID), "", 200); got != saved {
		t.Fatal("unconfirmed edit became visible")
	}
}
func TestGeneratedLogicalByteQuotaStillProtectsRetainedArtifacts(t *testing.T) {
	g := NewGenerated(filepath.Join(t.TempDir(), "generated.json"), testToken, nil)
	defer g.closeDB()
	// Store actual maximum-size resource strings. The bundle is valid but we never
	// install it or run a model. The first job that doesn't fit cannot leak a row.
	file := strings.Repeat("x", genFileLimit)
	b := generatedBundle{file, file, file}
	total := len(`{"apps":[],"jobs":[]}`) + 1
	for i := 0; i < genMaxJobs; i++ {
		j := genJob{ID: fmt.Sprintf("ready%d", i), BotID: "abu", AppID: "gen-one", Kind: "draft", Request: "build", Name: "Test", Status: "ready", Bundle: &b}
		raw, _ := json.Marshal(j)
		expected := total + len(raw)
		if i > 0 {
			expected++
		}
		code := g.setJob(j)
		if expected > genStoreLimit {
			if code != "generated_storage_limit" || g.broken {
				t.Fatalf("quota verdict %q", code)
			}
			if _, ok := g.jobByID(j.ID); ok {
				t.Fatal("oversized job remained")
			}
			var actual int
			if e := g.db.QueryRow(genBudgetSQL).Scan(&actual); e != nil || actual != total {
				t.Fatalf("charge drift: got %d want %d (%v)", actual, total, e)
			}
			return
		}
		if code != "" {
			t.Fatalf("premature quota error at %d: %s", expected, code)
		}
		total = expected
	}
	t.Fatal("did not reach retained-byte quota")
}

func TestGeneratedWorkerSettlesBeforeClosingDatabase(t *testing.T) {
	dir := t.TempDir()
	entered := make(chan struct{})
	release := make(chan struct{})
	space, e := NewSpace(dir, testToken, taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		close(entered)
		<-ctx.Done()
		<-release
		return "", ctx.Err()
	}))
	if e != nil {
		t.Fatal(e)
	}
	generatedCall(t, space.Handler, "POST", "/api/app-drafts", testToken, `{"id":"working","botId":"abu","appId":"gen-one","name":"One","request":"build","baseVersion":0}`, 201)
	taskSignal(t, entered)
	short, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
	defer cancel()
	if e = space.Shutdown(short); !errors.Is(e, context.DeadlineExceeded) {
		t.Fatalf("shutdown should time out: %v", e)
	}
	if e = space.generated.db.Ping(); e != nil {
		t.Fatal("closed under active model call", e)
	}
	close(release)
	ctx, stop := context.WithTimeout(context.Background(), 3*time.Second)
	defer stop()
	if e = space.Shutdown(ctx); e != nil {
		t.Fatal(e)
	}
	if space.generated.db.Ping() == nil {
		t.Fatal("generated connection not closed")
	}
	next, e := NewSpace(dir, testToken, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer next.Shutdown(ctx)
	if raw := generatedCall(t, next.Handler, "GET", "/api/app-drafts/working", testToken, "", 200); !strings.Contains(raw, `"status":"interrupted"`) {
		t.Fatal(raw)
	}
}

func TestSpaceInitFailurePreservesQueuedGeneratedJob(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "generated.json")
	state := genState{[]genApp{}, []genJob{{ID: "waiting", BotID: "abu", AppID: "gen-one", Kind: "draft", Name: "One", Request: "build", Status: "queued"}}}
	raw, e := json.Marshal(state)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, append(raw, '\n'), 0600); e != nil {
		t.Fatal(e)
	}
	intent := filepath.Join(dir, botDeletePendingName)
	if e = os.WriteFile(intent, []byte("invalid"), 0600); e != nil {
		t.Fatal(e)
	}
	var calls atomic.Int32
	if s, e := NewSpace(dir, testToken, taskProviderFunc(func(context.Context, []model.Message) (string, error) { calls.Add(1); return "", nil })); e == nil || s != nil {
		t.Fatal("space exposed before init finished")
	}
	if calls.Load() != 0 {
		t.Fatal("model ran although initialization failed")
	}
	assertNoSpaceFD(t, dir)
	if e = os.Remove(intent); e != nil {
		t.Fatal(e)
	}
	s, e := NewSpace(dir, testToken, nil)
	if e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	defer s.Shutdown(ctx)
	if raw := generatedCall(t, s.Handler, "GET", "/api/app-drafts/waiting", testToken, "", 200); !strings.Contains(raw, `"status":"queued"`) {
		t.Fatal(raw)
	}
}

func TestDamagedStoredDraftCannotExposeInvalidBundle(t *testing.T) {
	path := filepath.Join(t.TempDir(), "generated.json")
	genLegacyFixture(t, path)
	g := NewGenerated(path, testToken, nil)
	defer g.closeDB()
	if _, e := g.db.Exec(`UPDATE gen_jobs SET payload=json_set(payload,'$.bundle[0]','') WHERE id='v1'`); e != nil {
		t.Fatal(e)
	}
	generatedCall(t, g, "GET", "/api/app-drafts/v1/assets/index.html", testToken, "", 503)
}

func TestCatalogRejectsBrokenPublicationLinks(t *testing.T) {
	for name, fault := range map[string]string{
		"missing-app":              "DELETE FROM gen_apps",
		"missing-inactive-job":     "DELETE FROM gen_jobs WHERE id='v1'",
		"missing-inactive-receipt": "UPDATE gen_jobs SET payload=json_remove(payload,'$.publication') WHERE id='v1'",
		"crossed-pointers":         "UPDATE gen_apps SET meta=json_set(meta,'$.versions',json('[\"v2\",\"v1\"]'))",
		"wrong-receipt-app":        "UPDATE gen_jobs SET payload=json_set(payload,'$.publication.result.appId','gen-other') WHERE id='v1'",
	} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			path := filepath.Join(dir, "generated.json")
			genLegacyFixture(t, path)
			g := NewGenerated(path, testToken, nil)
			generatedCall(t, g, "GET", "/api/generated-apps", testToken, "", 200)
			if _, err := g.db.Exec(fault); err != nil {
				t.Fatal(err)
			}
			// A live catalog must not misrepresent damage, and neither must a reopened space.
			generatedCall(t, g, "GET", "/api/generated-apps", testToken, "", 503)
			if err := g.closeDB(); err != nil {
				t.Fatal(err)
			}
			s, err := NewSpace(dir, testToken, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer s.Shutdown(context.Background())
			generatedCall(t, s.Handler, "GET", "/api/generated-apps", testToken, "", 503)
			generatedCall(t, s.Handler, "GET", "/api/app-drafts/v2", testToken, "", 503)
			generatedCall(t, s.Handler, "GET", "/api/chat/messages", testToken, "", 200)
		})
	}
}

func assertNoSpaceFD(t *testing.T, dir string) {
	t.Helper()
	// On Linux additionally check that opening a non-serving, failed space didn't
	// retain any file descriptors in its private directory.
	if entries, e := os.ReadDir("/proc/self/fd"); e == nil {
		for _, v := range entries {
			dest, _ := os.Readlink(filepath.Join("/proc/self/fd", v.Name()))
			if strings.HasPrefix(dest, dir+"/") {
				t.Fatalf("failed init retained %s", filepath.Base(dest))
			}
		}
	}
}

func TestCatalogIndexesPreexistingSQLitePublications(t *testing.T) {
	path := filepath.Join(t.TempDir(), "generated.json")
	g := NewGenerated(path, testToken, nil)
	if got := generatedCall(t, g, "GET", "/api/generated-apps", testToken, "", 200); strings.TrimSpace(got) != `{"apps":[]}` {
		t.Fatal(got)
	}
	if err := g.closeDB(); err != nil {
		t.Fatal(err)
	}
	path = filepath.Join(t.TempDir(), "generated.json")
	genLegacyFixture(t, path)
	g = NewGenerated(path, testToken, nil)
	if _, err := g.db.Exec("DROP INDEX gen_published"); err != nil {
		t.Fatal(err)
	} // schema before this change
	if err := g.closeDB(); err != nil {
		t.Fatal(err)
	}
	g = NewGenerated(path, testToken, nil)
	defer g.closeDB()
	if got := generatedCall(t, g, "GET", "/api/generated-apps", testToken, "", 200); !strings.Contains(got, `"versions":[1,2]`) {
		t.Fatal(got)
	}
	requireIndex(t, g.db, genPublicationRows, "gen_published", genMaxApps*genMaxVersions+1)
}
