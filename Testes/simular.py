"""Testa o acesso pela nuvem contra servidores e cameras simulados do projeto ha-yoosee.

uso: simular.py <pasta do ha-yoosee> <programa de teste>
"""
import asyncio
import base64
import hashlib
import json
import random
import struct
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(sys.argv[1]).resolve() / "tests"))
import _support  # noqa: E402,F401
import fake_gwell  # noqa: E402
import fake_iot  # noqa: E402
import synth_av  # noqa: E402
from gwell import account, cloud, crypto, iot_media, kcp, mtp, relay  # noqa: E402

PROGRAMA = str(Path(sys.argv[2]).resolve())
SENHA = "Senha#Teste1"
QUADROS = 40
sorteio = random.Random(7)


def md5(b):
    return hashlib.md5(b).hexdigest()


def confere(nome, a, b):
    if a != b:
        raise SystemExit(f"FALHOU {nome}:\n  app:      {str(a)[:300]}\n  esperado: {str(b)[:300]}")
    print("ok", nome)


def contas():
    ficha = sorteio.randbytes(64).hex()
    acesso = "-2305843009213693950"
    antigo = cloud.P2PAccount(1, 0, 0, 0, 0, "-2101234567").legacy_user_id
    claro = b"Camera@2026".ljust(16, b"\0")
    chave, des = crypto._gw5_password_key(int(antigo) | 0x80000000), crypto._des_keys(crypto._DES_KEY)
    segredo = b"".join(bytes(x ^ y for x, y in zip(crypto._des_block(claro[o:o + 8], des, True), chave)) for o in (0, 8))
    segredo = base64.b64encode(segredo).decode()
    confere("segredo de teste", crypto.decrypt_gw5(antigo, segredo), "Camera@2026")
    senhas = ["123456", "123456789", "1234567890", "abc", "", SENHA, "Outra-Senha_99", "aaaaaa", "senha com espaço"]
    r = subprocess.run([PROGRAMA, "contas"], input=json.dumps({"ficha": ficha, "acesso": acesso, "senhas": senhas[:3] + senhas[4:],
                                                               "segredo": segredo}), capture_output=True, text=True, check=True)
    r = json.loads(r.stdout)
    unico = account.phone_uuid("cameras-iphone-pessoa@exemplo.com")
    confere("identificacao", r["unico"], unico)
    confere("usuario antigo", r["usuario_antigo"], antigo)
    confere("senhas", r["senhas"], [crypto.gw_encode_password(crypto.entry_pwd(s)) for s in senhas[:3] + senhas[4:]])
    confere("segredo", r["segredo"], "Camera@2026")

    chaves = account.AppKeys("id-app", "id-video", "token-app")
    h, b = account.build_login_request(chaves, "pessoa@exemplo.com", "segredo/ção", unique_id=unico, login_region="BR",
                                       language="en", region="BR", area="BR", now_ms=1766700000123, nonce=12345, rnd=17)
    corpo = r["entrada"]["corpo"]
    confere("corpo da entrada", json.loads(corpo), json.loads(b))
    _, segredo_h = account.anonymous_secure_key("id-video" + account.APP_VERSION, 1766700000, 17)
    pares = {k: h[k] for k in ("x-iotvideo-accessid", "x-iotvideo-nonce", "x-iotvideo-timestamp", "x-iotvideo-appid",
                               "x-iotvideo-appver")}
    pares |= {"host": account.LOGIN_HOST, "payload": hashlib.sha256(corpo.encode()).hexdigest()}
    h["x-iotvideo-signature"] = account.signature(pares, segredo_h)
    confere("cabecalho da entrada", r["entrada"]["cabecalho"], h)

    conta = cloud.P2PAccount(1, 0, 0, 0, 0, access_id=acesso, access_token=ficha, area="area", reg_region="BR")
    h, b = account.build_device_list_request(chaves, conta, unique_id=unico, region="BR", language="en",
                                             now_ms=1766700000123, nonce=777)
    corpo = r["lista"]["corpo"]
    confere("corpo da lista", json.loads(corpo), json.loads(b))
    pares = {k: h[k] for k in ("x-iotvideo-accessid", "x-iotvideo-nonce", "x-iotvideo-timestamp")}
    pares |= {"host": account.DEVICE_LIST_HOST, "payload": hashlib.sha256(corpo.encode()).hexdigest()}
    h["x-iotvideo-signature"] = account.token_signature(pares, ficha)
    confere("cabecalho da lista", r["lista"]["cabecalho"], h)


def filme(versao, som):
    """Quadros com tamanho de camera de verdade: um grande a cada 15."""
    videos, sons, tudo = [], [], b""
    for i in range(QUADROS):
        v = b"\0\0\0\1" + sorteio.randbytes(60000 if i % 15 == 0 else sorteio.randrange(800, 6000))
        s = tuple(som() for _ in range(i % 4))
        videos.append(md5(v))
        sons += [md5(x) for x in s]
        tudo += synth_av.frame(v, i * 66666, s, version=versao)
    return videos, sons, tudo


async def roda(*args):
    p = await asyncio.create_subprocess_exec(PROGRAMA, *map(str, args), stdout=asyncio.subprocess.PIPE)
    saida, _ = await asyncio.wait_for(p.communicate(), 40)
    return json.loads(saida.decode().strip().splitlines()[0])


class CameraGwell(fake_gwell.FakeCamera):
    """Camera de 8 digitos que responde so direto ou so pela ponte, e perde 1 pacote em cada 9."""

    def __init__(self, *a, ponte):
        super().__init__(*a)
        self.ponte, self.giros, self.saiu = ponte, [], 0

    async def start(self):
        await super().start()
        if self.ponte:  # o servidor simulado anuncia a ponte na porta seguinte a da camera
            self.port -= 1

    def out(self, data):
        self.saiu += 1
        if self.peer and self.saiu % 9:
            tipo = relay.TYPE_RELAY_DATA_IN if self.ponte else relay.TYPE_DIRECT_DATA
            self.tr.sendto(relay.build(tipo, data, self.quem if self.ponte else None), self.peer)

    def on(self, data, addr):
        f = relay.parse(data)
        assert f.check_ok
        if (f.dest_id is not None) != self.ponte:
            return
        if not f.is_ctrl:
            self.k_ctrl.input(f.payload)
            self.k_media.input(f.payload)
            return
        p = relay.parse_ping(f.payload)
        if p and p.is_ping:
            self.peer, self.quem = addr, p.src_id
            if self.k_ctrl is None:
                self.k_ctrl = kcp.KCP(p.link_id | 0x80000000, self.out)
                self.k_media = kcp.KCP(p.link_id & 0x7FFFFFFF, self.out)
            pong = relay.build_ping(relay.pong_for(p, self.dev_id, self.ponte))
            tipo = relay.TYPE_RELAY_CTRL_IN if self.ponte else relay.TYPE_DIRECT_CTRL
            self.tr.sendto(relay.build(tipo, pong, self.quem if self.ponte else None), addr)

    def handle(self, rec, ctrl):
        if rec.type == mtp.TYPE_AV:
            u = mtp.parse_user_data(rec.body)
            self.giros.append((u.builder, u.channel, u.sub_cmd))
        else:
            super().handle(rec, ctrl)


async def gwell(ponte):
    nome = "8 digitos, " + ("pela ponte" if ponte else "direto")
    videos, sons, tudo = filme(0x10, lambda: b"\x3c" + sorteio.randbytes(31))
    conta = cloud.P2PAccount(0x81234567, 33, 44, 11, 22)
    cam = CameraGwell(crypto.gw_encode_password(crypto.entry_pwd(SENHA)), fake_gwell.AvSource(tudo), ponte=ponte)
    srv = fake_gwell.FakeServer(conta, cam)
    await cam.start()
    await srv.start()
    r = await roda("gwell", srv.port, QUADROS, SENHA)
    confere(nome + ": erro", r["erro"], "")
    confere(nome + ": video", r["videos"], videos)
    confere(nome + ": som", (r["sons"], r["codec"], r["hevc"]), (sons, "amr", True))
    confere(nome + ": setas", cam.giros, [(2, 0, i) for i in range(4)])
    await asyncio.sleep(0.2)
    confere(nome + ": despedida", cam.closed_streams > 0, True)
    cam.close()
    srv.close()


def abre64(chave, dados, voltas=6):
    """Desfaz o rc5_64_encrypt do projeto de referencia."""
    m = 2 ** 64 - 1
    t, w = 2 * (voltas + 1), list(struct.unpack(f"<{len(chave) // 8}Q", chave))
    s = [(0xB7E151628AED2A6B + i * 0x9E3779B97F4A7C15) & m for i in range(t)]
    i = j = a = b = 0
    for _ in range(3 * max(t, len(w))):
        a = s[i] = fake_iot.iot._rotl64((s[i] + a + b) & m, 3)
        b = w[j] = fake_iot.iot._rotl64((w[j] + a + b) & m, a + b)
        i, j = (i + 1) % t, (j + 1) % len(w)
    saida = b""
    for a, b in struct.iter_unpack("<2Q", dados):
        for i in range(voltas, 0, -1):
            b = fake_iot.iot._rotl64((b - s[2 * i + 1]) & m, -a) ^ a
            a = fake_iot.iot._rotl64((a - s[2 * i]) & m, -b) ^ b
        saida += struct.pack("<2Q", (a - s[0]) & m, (b - s[1]) & m)
    return saida


class ServidorIoT(fake_iot.FakeServer):
    """O servidor de referencia usa uma chave fixa; o app sorteia uma nova a cada entrada."""

    def __init__(self, **k):
        super().__init__(**k)
        self.setas, self.perdidos = [], 0

    def seta(self, f, addr):
        """Aperta e solta. Perde o primeiro "soltou" da ultima direcao, para o app ter de repetir."""
        iot = fake_iot.iot
        um, para, de, numero, n = struct.unpack_from("<IQQIH", f.body)
        recado = f.body[28:28 + n]
        assert (um, para, de, len(f.body)) == (2, fake_iot.IOT_DEVICE, int(fake_iot.TERM_ID), 28 + n), f.body
        assert recado[:4] == b"\x01\xff\0\0"
        m = json.loads(recado[8:])
        assert m["type"] == 2
        passo = m["data"]["dir"], m["data"]["touchType"]
        if passo == (3, 1) and not self.perdidos:
            self.perdidos += 1
            return
        self.setas.append(passo)
        self.send(addr, f.magic, f.type, f.peer_id, f.seq, iot.OPT_SESSION | iot.OPT_ACK, bytes(8))
        volta = recado[:8] + b"{\"type\":2,\"err\":0}"
        self.send(addr, f.magic, f.type, f.peer_id, 700 + len(self.setas), iot.OPT_SESSION | iot.OPT_NEED_ACK,
                  struct.pack("<IQQIHH", 2, de, para, 900 + len(self.setas), len(volta), 0) + volta)

    def datagram_received(self, data, addr):
        iot = fake_iot.iot
        if data[:1] == b"\x7e" and data[1] == iot.FT_INNER:
            f = iot.decode(data, self.key)
            if not f.opt & iot.OPT_ACK and f.body[:4] == struct.pack("<I", 2):
                return self.seta(f, addr)
        if data[:1] == b"\x7f" and data[1] == iot.FT_CERTIFY:
            f = iot.decode(data)
            if not f.opt & iot.OPT_ACK:
                chave = abre64(fake_iot.TOKEN[48:64], f.body[8:40])
                assert iot.rc5_64_encrypt(fake_iot.TOKEN[48:64], chave) == f.body[8:40]
                assert struct.unpack_from("<I", f.body, 4)[0] == iot.material_hash(chave)
                fake_iot.MATERIAL = chave
        super().datagram_received(data, addr)


async def iot(espera):
    nome = "10 digitos" + (", com empurrao" if espera else "")
    videos, sons, tudo = filme(0, lambda: sorteio.randbytes(200))
    formato = synth_av.MAGIC + struct.pack("<BBH", 0, 1, 0) + bytes((4, 0, 0, 0))
    formato += struct.pack("<IHBBH2xI", 16000, 1024, 1, 15, 1280, 720)
    cam = fake_iot.FakeCamera(formato + tudo, wait_for_kick=espera, drop_every=9)
    tr, srv = await asyncio.get_running_loop().create_datagram_endpoint(
        lambda: ServidorIoT(camera=cam), local_addr=("127.0.0.1", 0))
    r = await roda("iot", srv.port, QUADROS, fake_iot.TERM_ID, fake_iot.TOKEN.hex())
    confere(nome + ": erro", r["erro"], "")
    confere(nome + ": video", r["videos"], videos)
    confere(nome + ": som", (r["sons"], r["codec"], r["hevc"]), (sons, "aac", False))
    confere(nome + ": setas", (srv.setas, srv.perdidos), ([(i, t) for i in range(4) for t in (0, 1)], 1))
    confere(nome + ": recibos das setas", srv.receipts, [901 + i for i in range(8)])
    await asyncio.sleep(0.2)
    confere(nome + ": despedida", bool(cam.hung_up), True)
    cam.stop()
    tr.close()


async def iot_recusas():
    loop = asyncio.get_running_loop()
    tr, srv = await loop.create_datagram_endpoint(lambda: ServidorIoT(token=bytes(64)), local_addr=("127.0.0.1", 0))
    r = await roda("iot", srv.port, 1, fake_iot.TERM_ID, fake_iot.TOKEN.hex())
    confere("sessao vencida", r["vencida"], True)
    tr.close()
    tr, srv = await loop.create_datagram_endpoint(lambda: ServidorIoT(error=8000), local_addr=("127.0.0.1", 0))
    r = await roda("iot", srv.port, 1, fake_iot.TERM_ID, fake_iot.TOKEN.hex())
    confere("camera desligada", "desligada" in r["erro"], True)
    tr.close()


async def tudo():
    await gwell(False)
    await gwell(True)
    await iot(False)
    await iot(True)
    await iot_recusas()


contas()
asyncio.run(tudo())
print("TODOS OS TESTES PASSARAM")
