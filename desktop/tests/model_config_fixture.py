"""Loopback global model configuration fixture. Requests are never logged with bodies."""
from http.server import ThreadingHTTPServer
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import threading
import time

import fixture


class Household(fixture.Api):
    def handle_api(self):
        if self.path != "/api/admin/model-config":
            if self.path == "/api/auth/me" and self.headers.get("Authorization") == "Bearer fixture-wrong-identity":
                if self.server.reverify:
                    fixture.calls.append(("GET", "/api/auth/me"))
                    return self.reply({"username": "another-member"})
                self.server.reverify = True
            return super().handle_api()
        auth = self.headers.get("Authorization", "")
        assert auth.startswith("Bearer fixture-") and not self.headers.get("Cookie")
        owner = auth.removeprefix("Bearer fixture-")
        if self.command == "GET":
            fixture.calls.append(("GET", self.path))
            if owner == "legacy":
                return self.reply({}, 404)
            if owner == "old-method":
                return self.reply({}, 405)
            if owner == "expired-admin":
                return self.reply({}, 401)
            if owner not in ("family", "wrong-identity", "cancel-read"):
                return self.reply({}, 403)
            if owner == "cancel-read":
                self.server.cancelled_reads += 1
                time.sleep(.4)
            return self.reply(self.server.config)
        assert self.command == "PUT" and owner == "family"
        assert fixture.calls[-1] == ("GET", "/api/auth/me")
        fixture.calls.append(("PUT", self.path))
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert set(body) == {"revision", "catalog", "baseUrl", "model", "apiKey", "providers"}
        assert body["revision"] == self.server.config["revision"]
        key = body.pop("apiKey")
        action = body["model"]
        if action == "key-required":
            return self.reply({"error": "model_key_required"}, 400)
        if action == "bad-config":
            return self.reply({"error": "invalid_model_config"}, 400)
        if action == "bad-request":
            return self.reply({"error": "invalid_request"}, 400)
        if action == "conflict":
            self.server.config["revision"] += " + remote update"
            return self.reply({"error": "model_config_changed"}, 409)
        if action == "bad-reply":
            return self.reply(dict(self.server.config, apiKey="opaque-fixture-key"))
        if action == "lost-save":
            self.close_connection = True
            return
        assert key in ("", "opaque-fixture-key")
        assert key or (self.server.config["keyConfigured"] and body["baseUrl"] == self.server.config["baseUrl"])
        previous = {provider["id"]: provider for provider in self.server.config["providers"]}
        seen_models = {row["id"] for row in body["catalog"]}
        assert len(seen_models) == len(body["catalog"])
        seen_providers = set()
        for provider in body["providers"]:
            assert set(provider) == {"id", "name", "baseUrl", "catalog", "apiKey"}
            assert provider["id"] not in seen_providers and provider["catalog"]
            seen_providers.add(provider["id"])
            before = previous.get(provider["id"])
            configured = provider.pop("apiKey")
            assert configured in ("", "opaque-extra-key", "opaque-rotated-key")
            assert configured or (before and before["keyConfigured"] and before["baseUrl"] == provider["baseUrl"])
            provider["keyConfigured"] = True
            for row in provider["catalog"]:
                assert row["id"] not in seen_models
                seen_models.add(row["id"])
        assert len(seen_providers) <= 7 and len(seen_models) <= 16
        self.server.config = dict(body, revision=body["revision"] + " +", keyConfigured=True)
        return self.reply(self.server.config)

    def reply(self, value, status=200):
        if self.path == "/api/bots/models" and self.server.config["keyConfigured"]:
            if self.server.catalog_delay:
                time.sleep(self.server.catalog_delay)
            default = dict(id="", name="服务默认模型", vision=False, destinationId="new-default")
            catalogs = [self.server.config["catalog"], *(p["catalog"] for p in self.server.config["providers"])]
            entries = [dict(id=row["id"], name=row["name"], vision=row["vision"], destinationId="named-dest")
                       for rows in catalogs for row in rows]
            value = {"models": [default, *entries]}
        return super().reply(value, status)


def serve():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Household)
    server.config = dict(baseUrl="", model="", keyConfigured=False, revision="opaque / 1", catalog=[], providers=[])
    server.cancelled_reads = 0
    server.catalog_delay = 0
    server.reverify = False
    return server


if __name__ == "__main__":
    with serve() as server, tempfile.TemporaryDirectory() as directory:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{server.server_port}"
            subprocess.run([sys.argv[1], url, str(Path(directory) / "preferences.json")], check=True, timeout=35)
            assert fixture.calls.count(("PUT", "/api/admin/model-config")) == 11, fixture.calls
            assert server.config["catalog"] == [
                {"id": "vision", "name": "读图更新", "model": "vision-next", "vision": True}]
            assert server.config["model"] == "configured-next" and not fixture.unsafe
            assert [p["catalog"][0]["id"] for p in server.config["providers"]] == ["writer"]
            assert server.cancelled_reads == 1
            print("model fixture: explicit PUTs, credential retention per provider, and flattened catalog")
        finally:
            server.shutdown()
            thread.join(2)
