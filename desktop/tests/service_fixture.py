"""Offline-only integrations. Never log headers, request targets, bodies or JPEGs."""
import ctypes as c
import subprocess
import sys
import os
import ssl
import tempfile
from urllib.parse import urlencode
import threading
from urllib.parse import urlsplit, parse_qs
from http.server import ThreadingHTTPServer
import json
import fixture


def frame():
    g = c.CDLL("libgdk_pixbuf-2.0.so.0")
    g.gdk_pixbuf_new.restype = c.c_void_p
    pix = c.c_void_p(g.gdk_pixbuf_new(0, 0, 8, 720, 1280))
    g.gdk_pixbuf_fill(pix, 0x6653afff)
    data = c.c_void_p()
    size = c.c_size_t()
    assert g.gdk_pixbuf_save_to_buffer(pix, c.byref(data), c.byref(size), b"jpeg", None, None)
    raw = c.string_at(data, size.value)
    g.g_object_unref(pix)
    g.g_free(data)
    return raw


image = frame()
attempt = "a" * 43
email = "offline@example.invalid"
control = "synthetic-control"
calls = []
grants = []
session = {}
mail = "awaiting_confirmation"
task = {}


class Local(fixture.Api):
    def handle_api(self):
        global mail, task
        route = urlsplit(self.path)
        p = route.path.removeprefix("/api/")
        if not p.startswith(("gmail/", "browser", "apps/")):
            return super().handle_api()
        bearer = self.headers["Authorization"]
        if p.endswith("/data"):
            assert bearer == "Bearer local-app"
            return self.reply({}, 401)
        assert bearer == "Bearer fixture-family"
        payload = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        op = p.split("/")[-1]
        calls.append(op)
        if p.endswith("/session"):
            return self.reply(dict(appToken="local-app", expiresAt="2030-01-01T00:00:00Z"))
        if p.startswith("gmail/"):
            if op == "status":
                state = dict(state=mail)
                if mail != "disconnected":
                    state["email"] = email
                if mail == "awaiting_confirmation":
                    state["attemptId"] = attempt
                return self.reply(state)
            if op == "confirm":
                assert payload == dict(email=email, attemptId=attempt, browserCode="12345678")
                mail = "connected"
                return self.reply(dict(state=mail,email=email))
            if op == "cancel":
                assert payload == dict(attemptId=attempt)
                mail = "disconnected"
                return self.reply(None, 204)
            if op == "disconnect":
                mail = "disconnected"
                return self.reply(dict(remoteRevocation="confirmed"))
            if op == "start" and isinstance(self.connection,ssl.SSLSocket) and calls.count("start")==1:
                callback = "https://127.0.0.1:%d/oauth/gmail/callback"%self.server.server_port
                query = urlencode(dict(response_type="code",state="s"*43,client_id="test.client",
                    access_type="offline",scope="https://www.googleapis.com/auth/gmail.readonly",
                    redirect_uri=callback,prompt="consent select_account",code_challenge="c"*43,code_challenge_method="S256"))
                mail = "awaiting_confirmation"
                return self.reply(dict(attemptId=attempt,authorizationUrl="https://accounts.google.com/o/oauth2/v2/auth?"+query))
            if op == "start":
                return self.reply(dict(attemptId=attempt, authorizationUrl="https://example.invalid/redirect"))
            meta = dict(id="msg", subject="LOCAL LETTER", receivedAt="2026-01-01T00:00:00Z", snippet="only local")
            meta["from"] = email
            if op == "inbox":
                return self.reply(dict(messages=[meta]))
            if op == "msg":
                return self.reply(dict(summary=meta,text="literal <html>mail</html>",truncated=False))
        identity = dict(id="test",ownerBotId="abu",name="Offline",grants=grants,revision=1)
        if session:
            identity["session"] = session.copy()
        if p == "browser":
            return self.reply(dict(enabled=True,identities=[identity]))
        if op == "ensure":
            return self.reply(identity)
        if op == "grants":
            assert payload == dict(botId="abu",granted=True,confirmShare=True,expectedRevision=1)
            grants.append("abu")
            return self.reply(identity)
        if op == "tasks":
            if self.command == "GET":
                return self.reply(dict(tasks=[task] if task else []))
            task = dict(payload,identityId="test",status="queued")
            return self.reply(task,201)
        if op == "cancel":
            task["status"]="cancelled"
            return self.reply(task)
        if op in ("sessions","claim"):
            assert "abu" in grants
            session.update(identityId="test",generation=2+len(calls),holder="manual",open=True)
            return self.reply(dict(session,token=control),201 if op=="sessions" else 200)
        if op == "screen":
            assert parse_qs(route.query) == dict(generation=[str(session["generation"])],token=[control])
            self.send_response(200)
            self.send_header("Content-Type","image/jpeg")
            self.send_header("Content-Length",str(len(image)))
            self.end_headers()
            self.wfile.write(image)
            return
        assert payload.get("generation")==session["generation"] and payload.get("token")==control
        if op == "release":
            session.update(holder="none",generation=session["generation"]+1)
            return self.reply(session)
        if op == "close":
            session.clear()
            return self.reply(dict(closed=True))
        if op == "input":
            action = payload["action"]
            calls.append(action)
            if action == "tap":
                assert 0<=payload["x"]<720 and 0<=payload["y"]<1280
            if action == "reload":
                return self.reply(dict(error="stale_generation"),409)
            return self.reply(session)
        return self.reply({},404)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer(("127.0.0.1",0),Local) as server:
        protocol="http"
        if sys.argv[1]=="--tls":
            sys.argv.pop(1)
            protocol="https"
            key,cert=tmp+"/key",tmp+"/cert"
            subprocess.run(["openssl","req","-x509","-nodes","-newkey","ec","-pkeyopt","ec_paramgen_curve:prime256v1",
                "-days","1","-subj","/CN=local","-addext","subjectAltName=IP:127.0.0.1","-keyout",key,"-out",cert],
                check=True,timeout=10,stderr=subprocess.DEVNULL)
            ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(cert,key)
            server.socket=ctx.wrap_socket(server.socket,server_side=True)
            os.environ["SSL_CERT_FILE"]=cert
        t=threading.Thread(target=server.serve_forever,daemon=True)
        t.start()
        try:
            subprocess.run([*sys.argv[1:], protocol+"://127.0.0.1:%d"%server.server_port], timeout=50,check=True)
        finally:
            print("actions:", ",".join(calls))
            server.shutdown()
            t.join(3)
