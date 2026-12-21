"""Run under Xvfb as a non-root user with two independently built archives."""
from pathlib import Path
import tempfile
import hashlib
import os
import subprocess as sp
import sys
import time


def deploy(op, archive=None):
    args=[setup,op]
    if archive:
        args.extend([archive,hashlib.sha256(archive.read_bytes()).hexdigest()])
    sp.run(args,check=True,timeout=12)


def launch(ver, use_menu):
    assert sp.check_output([app,"--version"],timeout=6).decode().strip()=="AbuDesktop.Release:"+ver
    if use_menu:
        sp.run(["gio","launch",entry],timeout=8,check=True)
    else:
        proc=sp.Popen([app])
    time.sleep(1.1)
    window=sp.check_output(["xdotool","search","--onlyvisible","--name","Abu "+ver],timeout=3).decode().splitlines()
    assert len(window)==1
    pid=sp.check_output(["xdotool","getwindowpid",window[0]],timeout=3).decode().strip()
    assert Path("/proc",pid,"exe").resolve()==app
    print("started",ver,"menu" if use_menu else "direct",flush=True)
    # Leave via Settings / Exit; no connection or external account required.
    def click(x,y):
        sp.run(["xdotool","mousemove",str(x),str(y),"click","1"],check=True,timeout=3)
        time.sleep(.45)
    if ver=="0.1.2":
        click(525,581)
        click(82,380)
    else:
        click(415,524)
        click(535,418 if ver=="0.1.0" else 444)
    if not use_menu:
        assert proc.wait(4)==0
    else:
        time.sleep(.7)
        assert not Path("/proc",pid,"exe").exists()


setup,old,new=map(lambda s:Path(s).resolve(),sys.argv[1:])
with tempfile.TemporaryDirectory() as directory:
    os.chdir(directory)
    os.environ["HOME"]=directory
    home=Path(directory)
    os.environ["XDG_DATA_HOME"]=str(home/".local/share")
    os.environ["XDG_CONFIG_HOME"]=str(home/".config")
    entry=home/".local/share/applications/local.abu.Desktop.desktop"
    app=home/".local/share/abu-desktop/current/abu"
    deploy("install",old)
    launch("0.1.1",False)
    deploy("upgrade",new)
    launch("0.1.2",True)
    deploy("rollback")
    launch("0.1.1",True)
    deploy("uninstall")
    assert not app.exists() and not entry.exists()
    print("clean install, real upgrade, menu launch, rollback, uninstall OK")
