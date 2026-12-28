"""Exercise the rendered document row callbacks in a real GTK/Xvfb window."""
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

import fixture
from gtk_window import Viewport, login
from gtk_tooltip import base_env, click, close, open_app, type_text

ids = tuple("doc-" + digit * 32 for digit in "123")
names = ("First.txt", "Middle.txt", "Last.txt")
parts = tuple(dict(segment=i, text=f"Passage {i}") for i in (1, 2, 3))
hits = ((ids[2], 3), (ids[0], 2), (ids[1], 1))
requests = []


class Documents(fixture.Api):
    def handle_api(self):
        route = urlsplit(self.path)
        root = "/api/chat/documents"
        if not route.path.startswith(root):
            return super().handle_api()
        q = parse_qs(route.query)
        assert self.command == "GET" and q["botId"] == ["abu"] and q["sessionId"] == ["default"], q
        assert self.headers.get("Authorization") == "Bearer fixture-docui"

        def info(id):
            return dict(id=id, name=names[ids.index(id)], format="txt", scope="temporary",
                        createdAt=fixture.now, segmentCount=len(parts),
                        textBytes=sum(len(part["text"]) for part in parts))

        suffix = route.path[len(root):]
        if suffix == "":
            requests.append(("list",))
            return self.reply({"documents": [info(id) for id in ids]})
        if suffix == "/search":
            requests.append(("search", q["q"][0]))
            matches = [dict(documentId=id, name=info(id)["name"], scope="temporary",
                            segment=n, excerpt=parts[n-1]["text"]) for id,n in hits]
            return self.reply(dict(hits=matches, more=False))
        id = suffix[1:]
        offset, limit = int(q["offset"][0]), int(q["limit"][0])
        requests.append(("read", id, offset, limit))
        value = dict(info(id), segments=parts[offset:offset+limit])
        if offset + limit < len(parts):
            value["nextOffset"] = offset + limit
        return self.reply(value)


def main(binary):
    with tempfile.TemporaryDirectory(prefix="abu-doc-ui-") as tmp,             ThreadingHTTPServer(("127.0.0.1", 0), Documents) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        probe = Viewport(tmp)
        app, win = open_app(binary, dict(base_env(tmp), **probe.env))

        def wait(predicate, expected):
            until = time.monotonic() + 5
            while not predicate():
                assert app.poll() is None and time.monotonic() < until, (expected, requests)
                time.sleep(.05)
            time.sleep(.3)

        def choose(caption, expected):
            count = len(requests)
            click(win, *probe.find(app, "button", caption))
            wait(lambda: len(requests) > count, expected)
            assert requests[count:] == [expected], (expected, requests[count:])
            print("GTK clicked row ->", expected, flush=True)

        def back_to_list():
            count = len(requests)
            click(win, *probe.find(app, "button", "返回文档清单"))
            wait(lambda: len(requests) > count, "return to document list")
            assert requests[count:] == [("list",)], requests[count:]

        def search():
            count = len(requests)
            entry, = probe.controls(app, "entry")
            click(win, *probe.point(entry))
            type_text("Passage")
            click(win, *probe.find(app, "button", "搜索原文"))
            wait(lambda: len(requests) > count, "search documents")
            assert requests[count:] == [("search", "Passage")], requests[count:]

        try:
            login(probe, app, win, f"http://127.0.0.1:{server.server_port}", "docui")
            wait(lambda: ("docui", "abu", "default") in fixture.pages, "initial chat")
            click(win, *probe.find(app, "button", "文档"))
            wait(lambda: requests == [("list",)], "open documents")
            choose("First.txt · 3 段", ("read", ids[0], 0, 20))
            back_to_list()
            choose("Middle.txt · 3 段", ("read", ids[1], 0, 20))
            back_to_list()
            search()
            choose("Last.txt · 第 3 段", ("read", hits[0][0], hits[0][1]-1, 1))
            back_to_list()
            search()
            choose("First.txt · 第 2 段", ("read", hits[1][0], hits[1][1]-1, 1))
            assert not [call for call in fixture.calls
                        if call[0] != "GET" and call[1] != "/api/auth/login"], fixture.calls
        finally:
            close(app)
            server.shutdown()
            thread.join(timeout=3)


if __name__ == "__main__":
    main(sys.argv[1])
