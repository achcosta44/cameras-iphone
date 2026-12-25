"""Cria os videos usados no celular simulado, no mesmo formato em que as cameras mandam.

uso: videos.py <pasta do ha-yoosee> <pasta de saida>
"""
import struct
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(sys.argv[1]).resolve() / "tests"))
import _support  # noqa: E402,F401
import synth_av  # noqa: E402

saida = Path(sys.argv[2])
saida.mkdir(parents=True, exist_ok=True)


def ffmpeg(*args):
    return subprocess.run(["ffmpeg", "-v", "error", *args, "-"], capture_output=True, check=True).stdout


def quadros(codec, tamanho, *extra):
    d = ffmpeg("-f", "lavfi", "-i", f"testsrc2=size={tamanho}:rate=15:duration=10", *extra, "-pix_fmt", "yuv420p", "-f", codec)
    if codec == "hevc":
        return [synth_av.HEVC_AUD + p for p in d.split(synth_av.HEVC_AUD) if p]
    return [p[1:] for p in d.split(synth_av.AUD) if p]


portao = quadros("hevc", "1920x1080", "-c:v", "libx265", "-preset", "ultrafast", "-b:v", "1200k", "-x265-params",
                 "aud=1:repeat-headers=1:keyint=30:min-keyint=30:scenecut=0:bframes=0:log-level=error")
rua = quadros("h264", "1280x720", "-c:v", "libx264", "-profile:v", "baseline", "-g", "30", "-b:v", "900k", "-x264-params", "aud=1")
assert len(portao) == len(rua) == 150, (len(portao), len(rua))

adts = ffmpeg("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=16000:duration=10", "-ac", "1", "-c:a", "aac", "-f", "adts")
aac = []
while adts:
    n = (adts[3] & 3) << 11 | adts[4] << 3 | adts[5] >> 5
    aac.append(adts[:n])
    adts = adts[n:]

(saida / "portao.bin").write_bytes(b"".join(synth_av.frame(v, i * 66666, (), version=0x10) for i, v in enumerate(portao)))
formato = synth_av.MAGIC + struct.pack("<BBH", 0, 1, 0) + bytes((4, 0, 0, 0)) + struct.pack("<IHBBH2xI", 16000, 1024, 1, 15, 1280, 720)
tudo, usados = formato, 0
for i, v in enumerate(rua):
    sons = []
    while usados * 64000 < (i + 1) * 66666 and usados < len(aac):
        sons.append(aac[usados])
        usados += 1
    tudo += synth_av.frame(v, i * 66666, tuple(sons), version=0)
(saida / "rua.bin").write_bytes(tudo)
# nota de 440 Hz em AMR 12.2 kbps, 2 segundos (o ffmpeg do Ubuntu nao cria AMR)
(saida / "amr.bin").write_bytes(bytes.fromhex(Path(__file__).with_name("amr440.txt").read_text()))
print("videos prontos", [(p.name, p.stat().st_size) for p in saida.glob("*.bin")])
