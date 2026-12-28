"""Real GTK regression for split origins and an acknowledged-but-delayed POST."""
from http.server import ThreadingHTTPServer
import os
import tempfile
import subprocess
import sys
import threading
import time
import fixture
from gtk_window import Viewport, login, wait_for_window


wrong = threading.Event()
verifying = threading.Event()
stored = threading.Event()
last = []


class Origin(fixture.Api):
    def handle_api(self):
        if self.path != "/api/auth/login":
            if self.headers.get("Authorization") != "Bearer fixture-" + self.server.owner:
                wrong.set()
                return self.reply({},401)
        if self.server.owner == "second":
            last.append((self.command,self.path.split("?")[0]))
            if self.path == "/api/auth/me":
                verifying.set()
                time.sleep(2.4)
        super().handle_api()

    def reply(self, value, status=200):
        if self.command=="POST" and self.path=="/api/chat/messages" and status==201:
            stored.set()
            time.sleep(1.7)
        super().reply(value,status)


def xd(*args):
    return subprocess.check_output(["xdotool",*map(str,args)],timeout=3).decode().strip()


def until(predicate):
    deadline=time.monotonic()+6
    while not predicate():
        assert not wrong.is_set(), "credential sent to wrong origin"
        assert app.poll() is None and time.monotonic()<deadline
        time.sleep(.04)
    time.sleep(.35)


with tempfile.TemporaryDirectory(prefix="abu-gtk-security-") as directory, ThreadingHTTPServer(("127.0.0.1",0),Origin) as a, ThreadingHTTPServer(("127.0.0.1",0),Origin) as b:
    threads=[]
    for server,owner in [(a,"family"),(b,"second")]:
        server.owner=owner
        t=threading.Thread(target=server.serve_forever,daemon=True)
        t.start()
        threads.append(t)
    probe=Viewport(directory)
    app=subprocess.Popen([sys.argv[1]],env=dict(os.environ,**probe.env))
    try:
        window=wait_for_window(app)
        xd("windowfocus", window)

        def tap(label, *, enabled=True):
            probe.click(app,window,"button",label,enabled=enabled)

        login(probe,app,window,"http://127.0.0.1:%d"%a.server_port,a.owner)
        until(lambda:("family","abu","default") in fixture.pages)
        tap("设置")
        tap("注销后切换服务器")
        login(probe,app,window,"http://127.0.0.1:%d"%b.server_port,b.owner)
        assert verifying.wait(3)
        tap("服务器与选项",enabled=False)
        tap("Abu · 菜单",enabled=False)
        xd("key","ctrl+k","ctrl+n","Escape")
        until(lambda:("second","abu","default") in fixture.pages)
        assert not wrong.is_set()
        print("GTK: two origins, pending identity kept immutable OK",flush=True)
        xd("key","ctrl+n")
        until(lambda: len(fixture.sessions["second","abu"])==2)
        probe.click(app,window,"edit")
        xd("key","ctrl+a","type","--delay",7,"single-submit")
        xd("key","Return")
        assert stored.wait(3)
        n=len(last)
        tap("历史",enabled=False)
        tap("星河",enabled=False)
        tap("更多",enabled=False)
        tap("设置",enabled=False)
        xd("key","ctrl+k","ctrl+n","ctrl+f","Escape")
        time.sleep(.5)
        assert len(last)==n
        until(lambda: ("POST","/api/chat/replies/stream") in last)
        time.sleep(.5)
        tap("发送",enabled=None)
        time.sleep(.6)
        assert last.count(("POST","/api/chat/messages"))==1
        assert last.count(("POST","/api/chat/replies/stream"))==1
        assert not wrong.is_set() and app.poll() is None
        print("GTK: delayed durable POST, no navigation loss, single reply OK")
    finally:
        app.terminate()
        app.wait(4)
        a.shutdown()
        b.shutdown()
        for t in threads:t.join(2)
