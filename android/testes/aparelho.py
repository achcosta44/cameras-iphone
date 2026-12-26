"""Abre o app num celular simulado e usa como uma pessoa usaria.

uso: aparelho.py <app de teste.apk> <app final.apk> <pasta das telas>
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

from PIL import Image

TESTE, FINAL, PASTA = sys.argv[1], sys.argv[2], Path(sys.argv[3])
PASTA.mkdir(parents=True, exist_ok=True)
APP = "br.cameras.yoosee"
falhas = []


def adb(*a, bruto=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=90)
    return r.stdout if bruto else (r.stdout + r.stderr).decode(errors="replace")


def tela(nome):
    (PASTA / f"{nome}.png").write_bytes(adb("exec-out", "screencap", "-p", bruto=True))


def registro():
    return adb("logcat", "-d", "-s", "Cameras:I")


def reprova(motivo):
    tela("falha")
    (PASTA / "registro.txt").write_text(adb("logcat", "-d", "-t", "3000"), encoding="utf-8")
    print(registro())
    print(adb("logcat", "-d", "-s", "AndroidRuntime:E", "System.err:W"))
    raise SystemExit("FALHOU " + motivo)


def espera(nome, cond, segundos=30):
    fim = time.time() + segundos
    while time.time() < fim:
        r = cond()
        if r:
            print("ok", nome, r if isinstance(r, str) else "", flush=True)
            return r
        time.sleep(0.7)
    print("FALHOU", nome, flush=True)
    tela("falha-" + re.sub(r"\W+", "-", nome))
    falhas.append(nome)


def acha(rotulo):
    adb("shell", "rm", "-f", "/sdcard/u.xml")
    adb("shell", "uiautomator", "dump", "/sdcard/u.xml")
    try:
        raiz = ET.fromstring(adb("exec-out", "cat", "/sdcard/u.xml", bruto=True))
    except ET.ParseError:
        return None
    for n in raiz.iter("node"):
        if rotulo.lower() in ((n.get("text") or "").lower(), (n.get("content-desc") or "").lower()):  # ha celular que poe em maiusculas
            x0, y0, x1, y1 = map(int, re.findall(r"\d+", n.get("bounds")))
            return (x0 + x1) // 2, (y0 + y1) // 2
    return None


def toca(rotulo):
    onde = espera("achar " + rotulo, lambda: acha(rotulo))
    if onde:
        adb("shell", "input", "tap", str(onde[0]), str(onde[1]))


def abre(*extra):
    adb("shell", "am", "start", "-n", f"{APP}/br.cameras.MainActivity", *extra)


def vivas():
    achadas = re.findall(r"(\S+ ao vivo .*)", registro())
    return len(achadas) >= 2 and " | ".join(achadas[-2:])


def fotos():
    return re.findall(r"camera_\S+\.jpg", adb("shell", "ls", "/sdcard/Pictures/Cameras"))


def sem_queda(quando):
    if "FATAL EXCEPTION" in adb("logcat", "-d", "-s", "AndroidRuntime:E"):
        reprova("o app fechou sozinho: " + quando)


print("Android", adb("shell", "getprop", "ro.build.version.release").strip())
r = adb("install", "-g", "-r", TESTE)
if "Success" not in r:
    reprova("instalar: " + r)
adb("logcat", "-c")
abre()
espera("tela de entrada", lambda: acha("Entrar"))
espera("cofre", lambda: "cofre ok" in registro())
tela("1-entrada")

adb("shell", "am", "force-stop", APP)
adb("logcat", "-c")
abre("--ez", "simulado", "true")
espera("duas cameras ao vivo", vivas, 60)
time.sleep(3)
tela("2-cameras")
espera("som AMR", lambda: re.search(r"som AMR 4[34]\d Hz, taxa 8000", registro()) and "440 Hz")

toca("Mover para a direita")
time.sleep(2)
espera("um toque, um passo, sem inverter", lambda: re.findall(r"10000001 giro (\d)", registro()) == ["0"], 5)
onde = acha("Mover para a esquerda")
if onde:
    adb("shell", "input", "swipe", *map(str, onde * 2), "1500")
    time.sleep(1)
    passos = re.findall(r"10000001 giro (\d)", registro())[1:]
    espera("segurar repete e soltar para", lambda: 3 <= len(passos) <= 7 and set(passos) == {"1"} and f"{len(passos)} passos", 1)

toca("Tirar foto")
if not espera("foto salva", lambda: bool(fotos())):
    reprova("foto")
time.sleep(1)
adb("pull", "/sdcard/Pictures/Cameras/" + fotos()[0], str(PASTA / "3-foto.jpg"))
foto = Image.open(PASTA / "3-foto.jpg").convert("RGB")
cores = len(set(foto.resize((192, 108)).getdata()))
if foto.size != (1920, 1080) or cores < 300:
    reprova(f"foto {foto.size}, {cores} cores")
print("ok foto em HD", foto.size, cores, "cores")
espera("foto na galeria", lambda: "camera_" in adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                                                  "--projection", "_display_name"))

toca("Destacar Porta da Rua")
espera("troca de camera", lambda: bool(acha("Controlando: Porta da Rua")))
espera("som AAC", lambda: re.search(r"som AAC 4[34]\d Hz, taxa 16000", registro()) and "440 Hz")
toca("Mover para cima")
espera("setas da Porta da Rua", lambda: registro().count("4300000001 giro 2") == 1)
tela("4-trocada")

adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
adb("shell", "settings", "put", "system", "user_rotation", "1")
time.sleep(4)
tela("5-deitado")
adb("shell", "settings", "put", "system", "user_rotation", "0")
time.sleep(2)
sem_queda("ao usar")

adb("logcat", "-c")
adb("shell", "input", "keyevent", "KEYCODE_HOME")
time.sleep(3)
abre()
espera("volta sozinho ao reabrir", vivas, 60)
time.sleep(2)
tela("6-reaberto")
sem_queda("ao reabrir")

adb("shell", "am", "force-stop", APP)
adb("shell", "appops", "set", APP, "REQUEST_INSTALL_PACKAGES", "allow")
abre("--ez", "simulado", "true", "--es", "origem", "http://10.0.2.2:8000/")
toca("Baixar e instalar")
espera("confirmacao do Android", lambda: next((n for n in ("Update", "Install") if acha(n)), None), 40)
tela("7-atualizar")
for n in ("Update", "Install"):
    if acha(n):
        toca(n)
        break
espera("versao nova instalada", lambda: "versionCode=9999" in adb("shell", "dumpsys", "package", APP), 60)
sem_queda("ao atualizar")

adb("uninstall", APP)
r = adb("install", FINAL)
if "Success" not in r:
    reprova("instalar o app final: " + r)
adb("logcat", "-c")
abre("--ez", "simulado", "true")
espera("app final abre na entrada", lambda: acha("Entrar"))
tela("8-final")
sem_queda("app final")
if falhas:
    reprova(", ".join(falhas))
print("TUDO CERTO")
