"""Isolated Xvfb + private D-Bus only. Run against the loopback client."""
import os
from pathlib import Path
import subprocess as sp
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import urlsplit
import fixture
from gtk_window import Viewport, login as submit_login

checks = 0


class Api(fixture.Api):
    def handle_api(self):
        global checks
        path = urlsplit(self.path).path
        if path == "/api/groups":
            return self.reply({}, 404)
        if path == "/api/tasks":
            assert self.headers["Authorization"] == "Bearer fixture-family"
            checks += 1
            print("task check",checks,flush=True)
            task = dict(id="task", botId="abu", sessionId="default", content="private", status="running" if checks==1 else "completed")
            return self.reply(dict(tasks=[task], modelConfigured=True, storageAvailable=True))
        super().handle_api()


def xd(*args):
    return sp.check_output(["xdotool",*map(str,args)],timeout=3).decode().strip()


def draft(value):
    window=xd("getwindowfocus")
    probe.click(int(xd("getwindowpid",window)),window,"edit")
    xd("type","--delay",8,value)


def wait(condition, limit=5):
    end=time.monotonic()+limit
    while not condition():
        assert time.monotonic()<end and app.poll() is None
        time.sleep(.12)
    time.sleep(.25)


def windows():
    p=sp.run(["xdotool","search","--onlyvisible","--name","Abu"],stdout=sp.PIPE,timeout=3)
    return p.stdout.decode().splitlines()


def login(user):
    window=xd("getwindowfocus")
    submit_login(probe,int(xd("getwindowpid",window)),window,"http://127.0.0.1:%d"%server.server_port,user)
    wait(lambda:(user,"abu","default") in fixture.pages)


def tap(label):
    window=xd("getwindowfocus")
    pid=int(xd("getwindowpid",window))
    probe.click(pid,window,"button",label)


def send(user,value):
    def enabled():
        pid=int(xd("getwindowpid",xd("getwindowfocus")))
        return any(row[9]=="1" for row in probe.controls(pid,"button","发送"))
    wait(enabled)
    tap("发送")
    wait(lambda:any(item.get("content")==value for item in fixture.pages[user,"abu","default"]))
    time.sleep(.6)


with tempfile.TemporaryDirectory(prefix="abu-gtk-system-") as directory, ThreadingHTTPServer(("127.0.0.1",0),Api) as server:
    t=threading.Thread(target=server.serve_forever,daemon=True)
    t.start()
    probe=Viewport(directory)
    app=sp.Popen([sys.argv[1]],env=dict(os.environ,**probe.env))
    bus=None
    try:
        wait(lambda:len(windows())==1)
        main=windows()[0]
        xd("windowfocus",main)
        login("family")
        draft("alpha")
        xd("key","ctrl+shift+n")
        wait(lambda:len(windows())==2)
        other=next(w for w in windows() if w!=main)
        assert "独立窗口" in xd("getwindowname",other)
        pid=xd("getwindowpid",other)
        assert Path("/proc",pid,"cmdline").read_bytes().split(b"\0")[1:]==[b"--private-window",b""]
        xd("windowfocus",other)
        login("second")
        draft("beta")
        send("second","beta")
        tap("设置")
        tap("退出本窗口")
        wait(lambda:windows()==[main])
        xd("windowfocus",main)
        send("family","alpha")
        print("two independent windows, no credentials on argv, distinct drafts OK",flush=True)
        tap("设置")
        tap("隐藏到托盘")
        assert main in windows() and checks==0
        print("absent tray preserved window; alerts initially off OK",flush=True)
        bus=sp.Popen([sys.argv[2]],stdout=sp.PIPE,text=True)
        time.sleep(.5)
        tap("开启系统通知")
        wait(lambda:checks==1)
        tap("隐藏到托盘")
        wait(lambda:not windows())
        assert bus.poll() is None
        peer=bus.stdout.readline().strip().split()[1]
        wait(lambda:checks>=4,13)
        def menu(method,*args):
            return sp.check_output(["gdbus","call","--session","--dest",peer,"--object-path","/Menu",
                "--method","com.canonical.dbusmenu."+method,*args],timeout=4).decode()
        layout=menu("GetLayout","0","2","[]")
        assert "显示" in layout and "退出" in layout
        sp.run(["gdbus","call","--session","--dest",peer,"--object-path","/StatusNotifierItem",
                "--method","org.kde.StatusNotifierItem.Activate","1","1"],check=True,timeout=4)
        wait(lambda:main in windows())
        xd("windowfocus",main)
        tap("关闭系统通知")
        time.sleep(.6)
        menu("Event","2","clicked","<0>","0")
        wait(lambda:not windows())
        bus.terminate()
        out=bus.communicate(timeout=3)[0].splitlines()
        wait(lambda:main in windows())
        assert out==["private notice","closed"],out
        xd("windowfocus",main)
        tap("退出本窗口")
        assert app.wait(4)==0
        print("SNI hide, activation, watcher loss recovery, one generic notification, close and exit OK")
    finally:
        if bus and bus.poll() is None:
            bus.terminate()
            bus.wait(3)
        if app.poll() is None:
            app.terminate()
            app.wait(4)
        server.shutdown()
        t.join(3)
