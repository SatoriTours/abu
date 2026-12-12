package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestBrowserGoogleSearchResumeRequiresOriginalEndpoint(t *testing.T) {
	cases := []struct {
		name string
		raw  string
	}{
		{"other google origin", "https://www.google.co.uk/search?q=query"},
		{"wrong path", "https://www.google.com/webhp?q=query"},
		{"duplicate q", "https://www.google.com/search?q=query&q=query"},
		{"different q", "https://www.google.com/search?q=other"},
		{"http downgrade", "http://www.google.com/search?q=query"},
		{"fragment", "https://www.google.com/search?q=query#fragment"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			b, runtimes, _ := newFakeBrowser(t, nil)
			defer b.Shutdown(context.Background())
			browserIdentityCreate(t, b, "default")
			browserGrant(t, b, "default", defaultBotID, true)
			runtime := runtimes.get("default")
			runtime.url = "https://www.google.com/search?q=query"
			runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
			runtime.title = "Before you continue to Google"
			runtime.text = "Before you continue"
			if status, body := browserGoogleTaskCreate(t, b, "default", "google-source-"+strings.ReplaceAll(tc.name, " ", "-"), "query"); status != http.StatusCreated {
				t.Fatalf("task: %d %s", status, body)
			}
			id := "google-source-" + strings.ReplaceAll(tc.name, " ", "-")
			browserWait(t, "search verification waiting", func() bool {
				task, ok := b.store.task(id)
				return ok && task.Status == browserTaskWaiting && task.Stage == googleStageSearchVerification
			})
			b.mu.Lock()
			generation := b.sessions["default"].generation
			b.mu.Unlock()
			status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
			if status != http.StatusOK {
				t.Fatalf("claim: %d %s", status, body)
			}
			var claimed browserSessionJSON
			if err := json.Unmarshal(body, &claimed); err != nil {
				t.Fatal(err)
			}
			runtime.mu.Lock()
			runtime.url = tc.raw
			if runtime.tabs != nil && runtime.activeTab != "" {
				runtime.tabs[runtime.activeTab] = tc.raw
			}
			runtime.title = "Google Search"
			runtime.text = "results"
			runtime.mu.Unlock()
			status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/"+id+"/resume", map[string]any{
				"generation": claimed.Generation, "token": claimed.Token,
			})
			if status != http.StatusOK {
				t.Fatalf("resume: %d %s", status, body)
			}
			browserWait(t, "source failure", func() bool {
				task, ok := b.store.task(id)
				return ok && task.Status == browserTaskFailed
			})
			task, _ := b.store.task(id)
			if task.Error != "google_source_changed" || strings.Contains(task.Result, "IANA") {
				t.Fatalf("unexpected accepted source: %+v", task)
			}
			runtime.mu.Lock()
			defer runtime.mu.Unlock()
			for _, call := range runtime.calls {
				if strings.HasPrefix(call, "navigate") && strings.Contains(call, "iana.org") {
					t.Fatalf("accepted source navigated to result: %s", call)
				}
			}
		})
	}
}

func TestBrowserGoogleSearchResumeAcceptsConfiguredOriginAndUniqueQuery(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.url = "https://www.google.com/search?q=query"
	runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
	runtime.title = "Before you continue to Google"
	runtime.text = "Before you continue"
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-source-ok", "query"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "waiting", func() bool {
		task, ok := b.store.task("google-source-ok")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	runtime.mu.Lock()
	runtime.url = "https://www.google.com/search?q=query&hl=en&num=10"
	if runtime.tabs != nil && runtime.activeTab != "" {
		runtime.tabs[runtime.activeTab] = runtime.url
	}
	runtime.title = "Google Search"
	runtime.text = "results"
	runtime.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/google-source-ok/resume", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	browserWait(t, "completion", func() bool {
		task, ok := b.store.task("google-source-ok")
		return ok && task.Status == browserTaskCompleted
	})
	task, _ := b.store.task("google-source-ok")
	if !strings.Contains(task.Result, "iana.org") || !strings.Contains(task.Result, "www.iana.org") {
		t.Fatalf("result missing accepted source: %s", task.Result)
	}
}
