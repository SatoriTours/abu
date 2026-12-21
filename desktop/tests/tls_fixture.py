"""Verify hostname and trust checks before sending credentials (loopback only)."""
from pathlib import Path
import os
import ssl
import subprocess
import sys
import tempfile
import threading
from fixture import serve, calls

with tempfile.TemporaryDirectory() as tmp:
    cert, key = Path(tmp, "cert.pem"), Path(tmp, "key.pem")
    for case in ("untrusted", "wrong-name", "trusted"):
        ip = "127.0.0.2" if case == "wrong-name" else "127.0.0.1"
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "ec",
                        "-pkeyopt", "ec_paramgen_curve:prime256v1", "-days", "1",
                        "-subj", "/CN=fixture", "-addext", "subjectAltName=IP:" + ip,
                        "-keyout", key, "-out", cert], stderr=subprocess.DEVNULL,
                       check=True, timeout=10)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cert, key)
        with serve() as server:
            server.socket = ctx.wrap_socket(server.socket, server_side=True)
            t = threading.Thread(target=server.serve_forever, daemon=True)
            t.start()
            try:
                env = os.environ.copy()
                if case != "untrusted":
                    env["SSL_CERT_FILE"] = str(cert)
                calls.clear()
                # Schannel ignores SSL_CERT_FILE. Never import the fixture into Windows ROOT.
                trusted = case == "trusted" and os.name != "nt"
                subprocess.run([sys.argv[1], "https://127.0.0.1:%d" % server.server_port,
                                "trusted" if trusted else "untrusted"],
                               env=env, timeout=10, check=True)
                assert bool(calls) == trusted
                print(case, "accepted" if trusted else "rejected", "OK")
            finally:
                server.shutdown()
                t.join()
