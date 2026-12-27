"""Real GTK regression for split origins and an acknowledged-but-delayed POST."""
from http.server import ThreadingHTTPServer
import os
import tempfile
import subprocess
import sys
import threading
import time
import fixture
from gtk_window import Viewport, wait_for_window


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


def click(x,y):
    xd("mousemove",x,y,"click",1)


def field(x,y,value):
    click(x,y)
    xd("key","ctrl+a","type","--delay",7,value)


def login(server):
    field(458,263,"http://127.0.0.1:%d"%server.server_port)
    field(458,342,server.owner)
    field(458,418,"test-only")
    click(500,505)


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
        xd("windowfocus", wait_for_window(app))
        login(a)
        until(lambda:("family","abu","default") in fixture.pages)
        click(*probe.find(app,"button","设置"))
        time.sleep(.35)
        click(*probe.find(app,"button","注销后切换服务器"))
        time.sleep(.55)
        login(b)
        assert verifying.wait(3)
        click(522,581)
        click(36,160)
        xd("key","ctrl+k","ctrl+n","Escape")
        until(lambda:("second","abu","default") in fixture.pages)
        assert not wrong.is_set()
        print("GTK: two origins, pending identity kept immutable OK",flush=True)
        xd("key","ctrl+n")
        until(lambda: len(fixture.sessions["second","abu"])==2)
        field(515,633,"single-submit")
        xd("key","Return")
        assert stored.wait(3)
        n=len(last)
        click(995,26)
        click(36,248)
        click(1086,26)
        click(*probe.find(app,"button","设置"))
        xd("key","ctrl+k","ctrl+n","ctrl+f","Escape")
        time.sleep(.5)
        assert len(last)==n
        until(lambda: ("POST","/api/chat/replies/stream") in last)
        time.sleep(.5)
        click(*probe.find(app,"button","发送"))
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
