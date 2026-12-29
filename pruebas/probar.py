"""Prueba la app en un emulador: emite la pantalla, la recibe como una tele y revisa el video."""
import base64, os, re, socket, struct, subprocess, sys, time
import xml.etree.ElementTree as ET

PKG = "com.alberto.pantallatele"

def adb(*a, check=True):
    r = subprocess.run(["adb", *a], capture_output=True, text=True)
    if check and r.returncode:
        raise RuntimeError(r.stdout + r.stderr)
    return r.stdout

def nodes():
    adb("shell", "rm", "-f", "/sdcard/u.xml", check=False)
    adb("shell", "uiautomator", "dump", "/sdcard/u.xml", check=False)
    try:
        return [n.attrib for n in ET.fromstring(adb("shell", "cat", "/sdcard/u.xml", check=False)).iter("node")]
    except ET.ParseError:
        return []

def tap(names, timeout=40):
    end = time.time() + timeout
    seen = []
    while time.time() < end:
        ns = nodes()
        seen = [n["text"] for n in ns if n["text"]]
        for n in ns:
            if n["text"].lower() in names:
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", n["bounds"]))
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                print("toco:", n["text"], flush=True)
                return
        time.sleep(1)
    raise RuntimeError(f"no aparece {names}; en pantalla: {seen}")

def read(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise RuntimeError("conexion cerrada")
        b += c
    return b

def frame(s):
    op, n = read(s, 2)
    if n == 126: n = struct.unpack(">H", read(s, 2))[0]
    elif n == 127: n = struct.unpack(">Q", read(s, 8))[0]
    return op & 15, read(s, n)

def probe(f, kind):
    out = subprocess.run(["ffmpeg", "-v", "error", "-i", f, "-fps_mode", "vfr", "-f", "null", "-"], capture_output=True, text=True).stderr
    info = subprocess.run(["ffprobe", "-v", "error", "-count_frames", "-show_entries",
                           "stream=codec_name,profile,width,height,nb_read_frames", "-of", "default=nw=1", f],
                          capture_output=True, text=True).stdout.split()
    print(kind, info, "errores:", out[:400] or "ninguno", flush=True)
    return int([i for i in info if i.startswith("nb_read_frames")][0].split("=")[1]), out

def main():
    adb("install", "-r", "-g", "PantallaTele.apk")
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", PKG + "/.MainActivity")
    tap({"empezar"})
    tap({"start now", "start", "start recording", "share screen"})
    time.sleep(4)
    print("pantalla:", [n["text"] for n in nodes() if n["text"]], flush=True)
    adb("forward", "tcp:8080", "tcp:8080")
    s = socket.create_connection(("127.0.0.1", 8080), 10)
    s.settimeout(30)
    s.sendall(b"GET /ws HTTP/1.1\r\nHost: 127.0.0.1:8080\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
              b"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + base64.b64encode(os.urandom(16)) + b"\r\n\r\n")
    h = b""
    while not h.endswith(b"\r\n\r\n"):
        h += read(s, 1)
    assert b" 101 " in h
    print(frame(s))
    tap({"aceptar"})
    print(frame(s))
    adb("shell", "input", "keyevent", "HOME")  # sigue emitiendo con la app en segundo plano
    v, a, cfg, start, times = b"", b"", None, None, []
    while start is None or time.time() - start < 15:
        op, d = frame(s)
        if op != 2: continue
        t, d = d[0], d[1:]
        if t == 0: cfg = d
        elif t in (1, 3): v += d
        else: a += d
        if t == 3:
            start = start or time.time()
            times.append(time.time())
    print("config:", cfg, "video:", len(v), "audio:", len(a), flush=True)
    open("v.mp4", "wb").write(v)
    nv, ev = probe("v.mp4", "video")
    print("mayor pausa entre fotogramas: %.2f s" % max(b - a for a, b in zip(times, times[1:])))
    pts = [float(x) for x in subprocess.run(["ffprobe", "-v", "error", "-show_entries", "packet=pts_time", "-of",
           "csv=p=0", "v.mp4"], capture_output=True, text=True).stdout.replace(",", " ").split()]
    gaps = [b - a for a, b in zip(pts, pts[1:])]
    print("tiempos: %d fotogramas, separacion min/max %.4f/%.4f s" % (len(pts), min(gaps), max(gaps)))
    assert min(gaps) > 0, "tiempos desordenados"
    assert nv > 150 and not ev, "video defectuoso"
    if b'"audio":true' in cfg:
        open("a.mp4", "wb").write(a)
        na, ea = probe("a.mp4", "audio")
        assert na > 400 and not ea, "audio defectuoso"
    # brillo medio: comprueba que no llega una imagen negra
    y = subprocess.run("ffmpeg -v error -sseof -1 -i v.mp4 -frames:v 1 -vf scale=64:36,format=gray -f rawvideo -",
                       shell=True, capture_output=True).stdout
    print("brillo min/medio/max:", min(y), sum(y) // len(y), max(y))
    assert max(y) - min(y) > 40, "imagen vacia"
    m = socket.create_connection(("127.0.0.1", 8080), 10)
    m.settimeout(15)
    m.sendall(b"GET /mjpeg HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n\r\n")
    b, limit = b"", time.time() + 30
    while b.count(b"\xff\xd8\xff") < 5:
        assert time.time() < limit, "el modo compatible no envia imagenes"
        b += m.recv(65536)
    print("modo compatible: ok")
    m.close(); s.close()
    adb("shell", "am", "start", "-n", PKG + "/.MainActivity")
    print("cierro", flush=True)
    tap({"parar"})
    tap({"empezar"})
    print("PRUEBA SUPERADA")

try:
    main()
except BaseException as e:
    print("FALLO:", repr(e), flush=True)
    log = adb("logcat", "-d", check=False).splitlines()
    print("\n".join([l for l in log if re.search(r"AndroidRuntime|pantallatele|MediaCodec|MediaProjection|libEGL", l)][-80:]))
    sys.exit(1)
if "FATAL EXCEPTION" in adb("logcat", "-d", "-b", "crash", check=False):
    print(adb("logcat", "-d", "-b", "crash")); sys.exit(1)
