"""Mira cómo vienen hoy los datos de la búsqueda de YouTube y de la lista de vídeos de un canal
(con las mismas cabeceras que la app), para escribir bien el código que los lee. Lo lanza explorar.yml."""
import json, re, sys, urllib.parse, urllib.request
from collections import Counter

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
HEAD = {"User-Agent": UA, "Accept-Language": "es-ES,es;q=0.9", "Cookie": "SOCS=CAI; CONSENT=YES+1"}

def get(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers=HEAD), timeout=30).read().decode("utf-8")

def post(url, body):
    req = urllib.request.Request(url, data=json.dumps(body).encode(), headers={**HEAD, "Content-Type": "application/json"})
    return json.loads(urllib.request.urlopen(req, timeout=30).read().decode("utf-8"))

def initial(html):
    m = re.search(r"var ytInitialData = (\{.*?\});</script>", html, re.S) or re.search(r"ytInitialData\"?\] ?= ?(\{.*?\});", html, re.S)
    return json.loads(m.group(1))

def walk(node, path=""):
    if isinstance(node, dict):
        for k, v in node.items():
            yield k, v, path
            yield from walk(v, path + "/" + k)
    elif isinstance(node, list):
        for v in node:
            yield from walk(v, path)

def cut(obj, n=2500):
    s = json.dumps(obj, ensure_ascii=False)
    return s[:n] + ("…" if len(s) > n else "")

def report(data, title):
    print(f"\n######## {title}")
    names = Counter(k for k, v, p in walk(data) if k.endswith(("Renderer", "ViewModel")) and isinstance(v, dict))
    print("renderers:", names.most_common(40))
    shown = set()
    for k, v, p in walk(data):
        if k in ("channelRenderer",) and k not in shown:
            shown.add(k)
            print(f"\n--- {k} (ruta {p[-160:]})\n{cut(v)}")
    tokens = [v["continuationEndpoint"]["continuationCommand"]["token"] for k, v, p in walk(data)
              if k == "continuationItemRenderer" and isinstance(v, dict) and "continuationEndpoint" in v
              and "continuationCommand" in v["continuationEndpoint"]]
    locks = [v for k, v, p in walk(data) if k == "lockupViewModel" and isinstance(v, dict)]
    print("lockups:", Counter(v.get("contentType") for v in locks))
    for v in [v for v in locks if v.get("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO"][:2]:
        print("\n--- lockupViewModel (vídeo), metadata\n" + cut(v.get("metadata"), 7000))
    vids = [v for k, v, p in walk(data) if k == "videoRenderer" and isinstance(v, dict)]
    for v in vids[:6]:
        short = "reelWatchEndpoint" in v.get("navigationEndpoint", {})
        print("vídeo:", v.get("videoId"), "| short" if short else "", "|", v.get("publishedTimeText"), "|", v.get("lengthText", {}).get("simpleText"),
              "|", v.get("viewCountText"), "|", [b.get("metadataBadgeRenderer", {}).get("label") for b in v.get("badges", [])],
              "| canal", v.get("ownerText", {}).get("runs", [{}])[0].get("navigationEndpoint", {}).get("browseEndpoint", {}).get("browseId"))
    print("\ncontinuaciones:", [t[:40] if t else t for t in tokens][:5])
    return tokens

q = sys.argv[1] if len(sys.argv) > 1 else "realidad virtual"
html = get("https://www.youtube.com/results?search_query=" + urllib.parse.quote(q) + "&hl=en&gl=ES")
cfg_version = re.search(r'"INNERTUBE_CLIENT_VERSION":"([^"]+)"', html)
cfg_key = re.search(r'"INNERTUBE_API_KEY":"([^"]+)"', html)
print("clientVersion:", cfg_version and cfg_version.group(1), "apiKey:", bool(cfg_key))
tokens = report(initial(html), f"BÚSQUEDA «{q}»")
context = {"client": {"clientName": "WEB", "clientVersion": cfg_version.group(1), "hl": "en", "gl": "ES"}}
if tokens:
    more = post("https://www.youtube.com/youtubei/v1/search?prettyPrint=false", {"context": context, "continuation": tokens[-1]})
    print("\nclaves arriba de la continuación:", list(more.keys()))
    report(more, "BÚSQUEDA, MÁS RESULTADOS")

# comparar formas de buscar: algunas búsquedas (palabrotas, por ejemplo) salen vacías en la web sin cuenta
VIDEO_KEYS = ("videoRenderer", "compactVideoRenderer", "videoWithContextRenderer", "lockupViewModel", "playlistVideoRenderer")

def count(data):
    c = Counter(k for k, v, p in walk(data) if k in VIDEO_KEYS and isinstance(v, dict))
    promo = [v for k, v, p in walk(data) if k == "backgroundPromoRenderer" and isinstance(v, dict)]
    text = cut(promo[0].get("title"), 200) if promo else ""
    return dict(c), text

def titles(data, n=12):
    out = []
    for k, v, p in walk(data):
        if k == "videoRenderer" and isinstance(v, dict):
            out.append("".join(r.get("text", "") for r in v.get("title", {}).get("runs", [])))
        elif k == "lockupViewModel" and isinstance(v, dict) and v.get("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO":
            out.append(v.get("metadata", {}).get("lockupMetadataViewModel", {}).get("title", {}).get("content", ""))
    return out[:n]

def try_search(name, fn):
    try:
        data = fn()
        found, promo = count(data)
        print(f"{name}: {found or 'nada'}{' | aviso: ' + promo if promo else ''}")
        if found:
            print("   títulos:", titles(data))
    except Exception as e:
        print(f"{name}: falla ({e})")

print("\n######## FORMAS DE BUSCAR «" + q + "»")
HEAD["Accept-Language"] = "es-ES,es;q=0.9"
api = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
web = {"clientName": "WEB", "clientVersion": cfg_version.group(1), "hl": "es", "gl": "ES"}
try_search("web (página, como la app)", lambda: initial(get("https://www.youtube.com/results?search_query=" + urllib.parse.quote(q) + "&hl=es&gl=ES")))
try_search("web, solo vídeos (sp)", lambda: initial(get("https://www.youtube.com/results?search_query=" + urllib.parse.quote(q) + "&sp=EgIQAQ%253D%253D&hl=es&gl=ES")))
try_search("API WEB", lambda: post(api, {"context": {"client": web}, "query": q}))
try_search("API WEB, solo vídeos", lambda: post(api, {"context": {"client": web}, "query": q, "params": "EgIQAQ%3D%3D"}))
try_search("API MWEB (móvil)", lambda: post(api, {"context": {"client": {"clientName": "MWEB", "clientVersion": "2.20251120.01.00", "hl": "es", "gl": "ES"}}, "query": q}))
try_search("API TV", lambda: post(api, {"context": {"client": {"clientName": "TVHTML5", "clientVersion": "7.20251120.13.00", "hl": "es", "gl": "ES"}}, "query": q}))
try_search("API WEB_REMIX (Music)", lambda: post("https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
           {"context": {"client": {"clientName": "WEB_REMIX", "clientVersion": "1.20251119.01.00", "hl": "es", "gl": "ES"}}, "query": q}))
try_search("API ANDROID", lambda: post(api, {"context": {"client": {"clientName": "ANDROID", "clientVersion": "20.10.38", "androidSdkVersion": 30,
           "hl": "es", "gl": "ES"}}, "query": q}))
for k, v, p in walk(post(api, {"context": {"client": {"clientName": "MWEB", "clientVersion": "2.20251120.01.00", "hl": "es", "gl": "ES"}}, "query": q})):
    if k == "videoWithContextRenderer" and isinstance(v, dict):
        print("\n--- videoWithContextRenderer (MWEB)\n" + cut(v, 3000))
        break

# buscar dentro de un canal (para "Mis canales")
HEAD["Accept-Language"] = "es-ES,es;q=0.9"
data = initial(get("https://www.youtube.com/channel/UCBJycsmduvYEL83R_U4JriQ/search?query=" + urllib.parse.quote("iphone") + "&hl=es&gl=ES"))
names = Counter(k for k, v, p in walk(data) if k.endswith(("Renderer", "ViewModel")) and isinstance(v, dict))
print("\n######## BUSCAR EN UN CANAL «iphone»:", names.most_common(25))
vids = [(k, v) for k, v, p in walk(data) if k in ("videoRenderer", "lockupViewModel") and isinstance(v, dict)]
for k, v in vids[:5]:
    if k == "videoRenderer":
        print(k, v.get("videoId"), v["title"].get("runs", [{}])[0].get("text"), v.get("publishedTimeText"), v.get("viewCountText"), v.get("lengthText", {}).get("simpleText"), "owner:", "ownerText" in v)
    else:
        print(k, v.get("contentId"), v.get("contentType"), cut(v.get("metadata"), 5000))
print("total:", len(vids), "continuaciones:", len([1 for k, v, p in walk(data) if k == "continuationItemRenderer"]))
