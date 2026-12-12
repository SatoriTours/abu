package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestBrowserGoogleLandingVerificationResumesSameResultPage(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
	runtime.title = "Just a moment"
	runtime.text = "Checking your browser before accessing."
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-landing", "iana example"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "landing verification waiting", func() bool {
		task, ok := b.store.task("google-landing")
		return ok && task.Status == browserTaskWaiting && task.Stage == googleStageLandingVerification && task.TargetHost == "www.iana.org"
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
	runtime.title = "IANA Example Domains"
	runtime.text = "The example domains are reserved for documentation."
	runtime.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/google-landing/resume", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	browserWait(t, "landing task completion", func() bool {
		task, ok := b.store.task("google-landing")
		if !ok || task.Status != browserTaskCompleted {
			return false
		}
		b.mu.Lock()
		defer b.mu.Unlock()
		return b.sessions["default"] != nil && b.sessions["default"].pageTask == ""
	})
	task, _ := b.store.task("google-landing")
	if !strings.Contains(task.Result, "IANA Example Domains") || !strings.Contains(task.Result, "reserved for documentation") {
		t.Fatalf("landing result not read from same page: %s", task.Result)
	}
	if _, ok := b.googleTarget("google-landing"); ok {
		t.Fatal("completed task kept private target state")
	}
	runtime.mu.Lock()
	searches := 0
	targetNavigations := 0
	for _, call := range runtime.calls {
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "google.com/search") {
			searches++
		}
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "iana.org") {
			targetNavigations++
		}
	}
	runtime.mu.Unlock()
	if searches != 1 || targetNavigations != 1 {
		t.Fatalf("search navigations=%d target navigations=%d", searches, targetNavigations)
	}
}

func TestGoogleLandingMentionIsNotAVerificationPage(t *testing.T) {
	ordinary := googlePage{url: "https://example.org/article", title: "What is CAPTCHA?", text: "A CAPTCHA is a test. The page mentions 人机验证 and verify you are human in an article."}
	if googleLandingVerification(ordinary) {
		t.Fatal("ordinary article mentioning CAPTCHA was treated as a challenge page")
	}
	if !googleLandingVerification(googlePage{title: "Just a moment...", text: "Checking your browser."}) {
		t.Fatal("challenge title was not recognized")
	}
}
