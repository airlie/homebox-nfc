#!/usr/bin/env python3
"""
Checks that a Homebox server still answers the API calls homebox-nfc makes, in the shapes the
app parses. Run by .github/workflows/homebox-check.yml against the latest Homebox demo image,
so a breaking Homebox release shows up before you upgrade your own server.

It mirrors app/src/main/java/io/github/homeboxnfc/homebox/HomeboxClient.kt and EntityInfo.kt.
If you change what those send or read, change this too.

Usage: homebox-api-check.py [base-url] [username] [password]
Defaults to the demo container: http://localhost:7745 with the demo account.
Python standard library only. Creates a few entries and a tag on that server; use a test server.
"""
import base64
import json
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:7745").rstrip("/") + "/api/v1"
USER = sys.argv[2] if len(sys.argv) > 2 else "demo@example.com"
PASSWORD = sys.argv[3] if len(sys.argv) > 3 else "demodemo"

# An 8x8 grey JPEG, enough for an attachment upload.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYyLjExLjEwMAD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJ"
    "CQgICAgJCQoKCgwMCwsODg4RERT/xABKAAEAAAAAAAAAAAAAAAAAAAAAAQEAAAAAAAAAAAAAAAAAAAAAEAEAAAAAAAAAAAAAAAAAAAAAEQEAAAAAAAAA"
    "AAAAAAAAAAAA/8AAEQgACAAIAwEiAAIRAAMRAP/aAAwDAQACEQMRAD8AAA//2Q=="
)

failures = []
token = None


def call(method, path, body=None, auth=True, raw=None, content_type=None):
    headers = {"Accept": "application/json"}
    data = None
    if raw is not None:
        data = raw
        headers["Content-Type"] = content_type
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    if auth:
        headers["Authorization"] = token if token.startswith("Bearer ") else "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            text = r.read().decode() or "null"
            return json.loads(text) if text.strip()[:1] in "[{" or text.strip() == "null" else text
    except urllib.error.HTTPError as e:
        raise AssertionError(f"{method} {path} -> HTTP {e.code}: {e.read().decode()[:300]}") from None


def check(name, fn):
    try:
        result = fn()
        print(f"ok    {name}")
        return result
    except Exception as e:  # report every failure, not just the first
        print(f"FAIL  {name}: {e}")
        failures.append(name)
        return None


def need(cond, what):
    if not cond:
        raise AssertionError(what)


# ---- status and login (Settings: Test connection, Log in) ----------------------------------

def status():
    s = call("GET", "/status", auth=False)
    need(isinstance(s, dict) and isinstance(s.get("build"), dict), "status has no build object")
    v = s["build"].get("version")
    need(v, "status.build.version missing")
    return v


version = check("GET /status has build.version", status)
print(f"      Homebox {version}")


def login():
    global token
    s = call("POST", "/users/login", {"username": USER, "password": PASSWORD, "stayLoggedIn": True}, auth=False)
    need(s.get("token"), "login returned no token")
    token = s["token"]
    # The app asks for a 5-year key: Homebox's default is only 30 days.
    want = (datetime.now(timezone.utc) + timedelta(days=5 * 365)).strftime("%Y-%m-%dT%H:%M:%SZ")
    k = call("POST", "/users/self/api-keys", {"name": "homebox-nfc api check", "expiresAt": want})
    need(k.get("token"), "API key creation returned no token")
    need(str(k.get("expiresAt", "")).startswith(want[:10]), f"API key expiresAt is {k.get('expiresAt')}, asked for {want}")
    token = k["token"]  # the app uses the API key from here on


check("login, then create and use an API key", login)
if token is None:
    print("Can't continue without a login.")
    sys.exit(1)


def who():
    u = call("GET", "/users/self")
    item = u.get("item") or {}
    need(item.get("name") or item.get("email"), "users/self has no item.name or item.email")


check("GET /users/self has item.name", who)

# ---- tree (the saved copy every mode works from) -------------------------------------------


def walk(nodes, out):
    for n in nodes:
        need(isinstance(n.get("id"), str) and n["id"], "tree node without id")
        need("name" in n and "type" in n, f"tree node {n.get('id')} missing name/type")
        out.append(n)
        walk(n.get("children") or [], out)
    return out


def tree():
    t = call("GET", "/entities/tree?withItems=true")
    need(isinstance(t, list) and t, "tree is not a non-empty list")
    nodes = walk(t, [])
    types = {n["type"] for n in nodes}
    need("location" in types, f"no node has type 'location' (types: {types})")
    return nodes


nodes = check("GET /entities/tree?withItems=true (id, name, type, children)", tree) or []
locations = [n for n in nodes if n["type"] == "location"]
if len(locations) < 2:
    print("Need at least two locations to continue.")
    sys.exit(1)
loc_a, loc_b = locations[0], locations[1]

# ---- tags (NFC Tagged) ---------------------------------------------------------------------

tag_name = "NFC Tagged api-check " + uuid.uuid4().hex[:6]


def ensure_tag():
    tags = call("GET", "/tags")
    need(isinstance(tags, list), "GET /tags is not a list")
    t = call("POST", "/tags", {"name": tag_name, "description": "Has an NFC tag (written by homebox-nfc)"})
    need(t.get("id"), "POST /tags returned no id")
    tags = call("GET", "/tags")
    need(any(x.get("name") == tag_name and x.get("id") == t["id"] for x in tags), "new tag not listed by name and id")
    return t["id"]


tag_id = check("GET/POST /tags (find or create NFC Tagged)", ensure_tag)

# ---- Add items: create an item in a location ------------------------------------------------


def create():
    e = call("POST", "/entities", {"name": "api-check item", "parentId": loc_a["id"]})
    need(e.get("id"), "POST /entities returned no id")
    return e["id"]


item_id = check("POST /entities {name, parentId} creates an item", create)
if item_id is None:
    print("Can't continue without an item.")
    sys.exit(1)

# ---- marking a written tag: tagIds, then custom fields -------------------------------------


def entity_info(o):
    """The fields EntityInfo.from reads."""
    need(o.get("id"), "entity has no id")
    need(isinstance(o.get("entityType"), dict) and "isLocation" in o["entityType"], "entity has no entityType.isLocation")
    need(isinstance(o.get("parent"), dict) and o["parent"].get("id"), "entity has no parent.id")
    need(isinstance(o.get("location"), dict) and o["location"].get("id"), "entity has no location.id")
    need(isinstance(o.get("tags"), list), "entity has no tags list")
    need(isinstance(o.get("fields"), list), "entity has no fields list")
    return o


def get_entity():
    o = entity_info(call("GET", f"/entities/{item_id}"))
    need(o["entityType"]["isLocation"] is False, "new item is marked as a location")
    need(o["parent"]["id"] == loc_a["id"], "new item isn't in the location it was created in")


check("GET /entities/{id} has entityType, parent, location, tags, fields", get_entity)


def patch_tags():
    call("PATCH", f"/entities/{item_id}", {"id": item_id, "tagIds": [tag_id]})
    o = call("GET", f"/entities/{item_id}")
    need([t.get("id") for t in o.get("tags", [])] == [tag_id], "tagIds didn't stick")


if tag_id:
    check("PATCH /entities/{id} {tagIds}", patch_tags)


def to_update(e, values):
    """Port of HomeboxClient.toUpdate."""
    u = json.loads(json.dumps(e))
    for k in ["tags", "parent", "location", "entityType", "attachments", "children",
              "createdAt", "updatedAt", "imageId", "thumbnailId", "itemCount", "totalPrice"]:
        u.pop(k, None)
    u["tagIds"] = [t["id"] for t in e.get("tags") or [] if t.get("id")]
    if (e.get("parent") or {}).get("id"):
        u["parentId"] = e["parent"]["id"]
    if (e.get("entityType") or {}).get("id"):
        u["entityTypeId"] = e["entityType"]["id"]
    if not u.get("locationId"):
        u.pop("locationId", None)
    remaining = dict(values)
    fields = []
    for f in e.get("fields") or []:
        f = dict(f)
        key = next((k for k in remaining if k.lower() == (f.get("name") or "").lower()), None)
        if key is not None:
            f["type"] = "text"
            f["textValue"] = remaining.pop(key)
        fields.append(f)
    for name, value in remaining.items():
        fields.append({"name": name, "type": "text", "textValue": value})
    u["fields"] = fields
    return u


def set_fields():
    values = {"NFC Tag": "04:A2:3B:1C:55:80:00", "Location verified": "2026-01-01"}
    call("PUT", f"/entities/{item_id}", to_update(call("GET", f"/entities/{item_id}"), values))
    # Update one again: an existing field must be changed in place, not duplicated.
    call("PUT", f"/entities/{item_id}", to_update(call("GET", f"/entities/{item_id}"), {"Location verified": "2026-02-02"}))
    o = call("GET", f"/entities/{item_id}")
    got = {f.get("name"): f.get("textValue") for f in o.get("fields", [])}
    need(got.get("NFC Tag") == values["NFC Tag"], f"NFC Tag field not saved (fields: {got})")
    need(got.get("Location verified") == "2026-02-02", f"Location verified not updated (fields: {got})")
    need(len([f for f in o["fields"] if f.get("name") == "Location verified"]) == 1, "field was duplicated")
    need([t.get("id") for t in o.get("tags", [])] == ([tag_id] if tag_id else []), "PUT dropped the tags")
    need(o["parent"]["id"] == loc_a["id"], "PUT moved the item")


check("PUT /entities/{id} sets custom text fields, keeps tags and parent", set_fields)


# ---- Add items offline: tags link to a search for the tag's ID (HomeboxClient.findByNfcUid) --


def search_by_uid():
    # The app writes searchUrl() as <base>/items?q=<URL-encoded UID>, and finds the item the same way.
    o = call("GET", "/entities?q=" + urllib.parse.quote_plus("04:A2:3B:1C:55:80:00") + "&pageSize=20")
    need(isinstance(o.get("items"), list), "search response has no items")
    need(any(x.get("id") == item_id for x in o["items"]), "search by the NFC Tag field's value didn't find the item")


check("GET /entities?q=<tag ID> finds the item by its NFC Tag field", search_by_uid)


def tagged_list():
    o = call("GET", f"/entities?tags={urllib.parse.quote(tag_id)}&page=1&pageSize=100")
    need(isinstance(o.get("items"), list) and "total" in o, "list response has no items/total")
    need(any(x.get("id") == item_id for x in o["items"]), "tagged item not returned by ?tags=")


if tag_id:
    check("GET /entities?tags=&page=&pageSize= (items, total)", tagged_list)

# ---- Erase tags: unmark, rename, record as given away, archive -----------------------------


def erase_updates():
    # Remove the tag (PATCH tagIds) and the NFC Tag field (PUT without it).
    call("PATCH", f"/entities/{item_id}", {"id": item_id, "tagIds": []})
    e = call("GET", f"/entities/{item_id}")
    need(not e.get("tags"), "tag not removed")
    u = to_update(e, {})
    u["fields"] = [f for f in u["fields"] if f.get("name") != "NFC Tag"]
    u["name"] = "[Given away] " + e["name"]
    u["archived"] = True
    u["soldTo"] = "Donated"
    u["soldDate"] = "2026-01-01T00:00:00Z"
    call("PUT", f"/entities/{item_id}", u)
    o = call("GET", f"/entities/{item_id}")
    names = [f.get("name") for f in o.get("fields", [])]
    need("NFC Tag" not in names, f"NFC Tag field not removed (fields: {names})")
    need("Location verified" in names, "other fields were lost")
    need(o.get("name", "").startswith("[Given away] "), "name prefix not saved")
    need(o.get("archived") is True, "archived not saved")
    need(o.get("soldTo") == "Donated" and str(o.get("soldDate", "")).startswith("2026-01-01"), "sold fields not saved")
    # Put it back for the checks after this one.
    call("PATCH", f"/entities/{item_id}", {"id": item_id, "tagIds": [tag_id]})


if tag_id:
    check("Erase: remove tag, delete field, rename, archive, Sold to/date", erase_updates)

# ---- Inventory: move an item to another location -------------------------------------------


def move():
    call("PATCH", f"/entities/{item_id}", {"id": item_id, "parentId": loc_b["id"]})
    o = call("GET", f"/entities/{item_id}")
    need(o["parent"]["id"] == loc_b["id"], "PATCH parentId didn't move the item")
    need(o["location"]["id"] == loc_b["id"], "location didn't follow the move")
    tagged = [t.get("id") for t in o.get("tags", [])]
    need(tagged == ([tag_id] if tag_id else []), "move dropped the tags")


check("PATCH /entities/{id} {parentId} moves it", move)

# ---- Add items: photo upload ---------------------------------------------------------------


def upload():
    boundary = "----homeboxnfc" + uuid.uuid4().hex
    parts = []
    for name, value in [("name", "photo.jpg"), ("type", "photo"), ("primary", "true")]:
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode())
    parts.append(
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="photo.jpg"\r\n'
        f"Content-Type: image/jpeg\r\n\r\n".encode() + TINY_JPEG + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode())
    call("POST", f"/entities/{item_id}/attachments", raw=b"".join(parts),
         content_type=f"multipart/form-data; boundary={boundary}")
    o = call("GET", f"/entities/{item_id}")
    need(any(a.get("type") == "photo" for a in o.get("attachments", [])), "no photo attachment after upload")


check("POST /entities/{id}/attachments (multipart photo, primary)", upload)

print()
if failures:
    print(f"{len(failures)} check(s) failed against Homebox {version}: " + "; ".join(failures))
    sys.exit(1)
print(f"All checks passed against Homebox {version}.")
