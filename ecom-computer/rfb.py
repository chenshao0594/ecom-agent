"""Minimal RFB 3.8 client-side gate for a fixed-size kiosk. No clipboard or extensions."""
import asyncio
import socket
import struct
from contextlib import asynccontextmanager, suppress


class KioskInput:
    def __init__(self, viewer):
        self.viewer = viewer
        self.buffer = bytearray()
        self.handshake = 0

    def feed(self, chunk):
        self.buffer.extend(chunk)
        if len(self.buffer) > 65536:
            raise ValueError("oversize RFB message")
        out = bytearray()
        while self.buffer:
            if self.handshake < 3:
                n = (12, 1, 1)[self.handshake]
                if len(self.buffer) < n:
                    break
                data = bytes(self.buffer[:n])
                if data not in ((b"RFB 003.008\n",), (b"\x01",), (b"\x00", b"\x01"))[self.handshake]:
                    raise ValueError("unexpected RFB handshake")
                self.handshake += 1
                del self.buffer[:n]
                out.extend(data)
                continue
            kind = self.buffer[0]
            if kind == 2:
                if len(self.buffer) < 4:
                    break
                count = int.from_bytes(self.buffer[2:4], "big")
                if count > 100:
                    raise ValueError("too many encodings")
                size = 4 + 4 * count
            else:
                size = {0: 20, 3: 10, 4: 8, 5: 6}.get(kind)
                if not size:
                    raise ValueError("unsupported RFB extension")
            if len(self.buffer) < size:
                break
            msg = bytes(self.buffer[:size])
            del self.buffer[:size]
            if kind == 2:
                # Fixed allowlist also disables QEMU key events, file transfers and remote resizing.
                ids = struct.unpack(">" + "i" * count, msg[4:])
                allowed = [i for i in ids if i in (0, 1, 2, 5, 6, 7, 16, -239, -224)
                           or -256 <= i <= -247 or -32 <= i <= -23]
                if 0 not in allowed:
                    allowed.append(0)
                msg = struct.pack(">BBH" + "i" * len(allowed), 2, 0, len(allowed), *allowed)
            if kind == 4:
                key = int.from_bytes(msg[4:], "big")
                if self.viewer or not (32 <= key <= 126 or key in (0xff08, 0xff09, 0xff0d, 0xff1b,
                        0xff50, 0xff51, 0xff52, 0xff53, 0xff54, 0xff55, 0xff56, 0xff57,
                        0xffe1, 0xffe2, 0xffff, 0xff8d) or 0xffb0 <= key <= 0xffb9):
                    continue
            if kind == 5:
                _, buttons, x, y = struct.unpack(">BBHH", msg)
                if self.viewer or buttons & ~25 or x >= 1024 or y >= 720:
                    continue
            out.extend(msg)
        return bytes(out)


async def terminate(process):
    if process and process.returncode is None:
        with suppress(ProcessLookupError):
            process.terminate()
        try:
            await asyncio.wait_for(process.wait(), 2)
        except asyncio.TimeoutError:
            with suppress(ProcessLookupError):
                process.kill()
            await process.wait()


@asynccontextmanager
async def bridge(env, viewer):
    # inetd uses a private socketpair. No TCP listener, shared password, or exposed VNC port.
    local, child = socket.socketpair()
    vnc = writer = None
    try:
        vnc = await asyncio.create_subprocess_exec(
            "x11vnc", "-inetd", "-display", env["DISPLAY"], "-auth", env["XAUTHORITY"],
            "-rfbversion", "3.8", "-quiet", "-nopw", "-noremote", "-nolookup", "-nosel",
            "-noclipboard", "-noxdamage", *(["-viewonly"] if viewer else []),
            env=env, stdin=child, stdout=child, stderr=asyncio.subprocess.DEVNULL)
        child.close()
        reader, writer = await asyncio.open_connection(sock=local)
        yield reader, writer
    finally:
        if writer:
            writer.close()
        else:
            local.close()
        child.close()
        await terminate(vnc)


async def probe(env):
    # Private display only. Complete protocol setup without requesting any pixels or sending input.
    async with bridge(env, True) as (reader, writer):
        version = await reader.readexactly(12)
        if version != b"RFB 003.008\n":
            raise RuntimeError("RFB version unavailable")
        writer.write(version)
        count = (await reader.readexactly(1))[0]
        methods = await reader.readexactly(count)
        if 1 not in methods:
            raise RuntimeError("RFB bridge unavailable")
        writer.write(b"\x01")
        if await reader.readexactly(4) != bytes(4):
            raise RuntimeError("RFB setup failed")
        writer.write(b"\x01")
        header = await reader.readexactly(24)
        if struct.unpack(">HH", header[:4]) != (1024, 720):
            raise RuntimeError("RFB screen size mismatch")


async def relay(ws, env, viewer, authorize):
    async with bridge(env, viewer) as (reader, writer):
        gate = KioskInput(viewer)

        async def incoming():
            while True:
                data = gate.feed(await ws.receive_bytes())
                if data:
                    await authorize()
                    writer.write(data)
                    await writer.drain()

        async def outgoing():
            while data := await reader.read(65536):
                await ws.send_bytes(data)

        async def check():
            while True:
                await asyncio.sleep(0.65)
                await authorize()

        tasks = [asyncio.create_task(fn()) for fn in (incoming, outgoing, check)]
        try:
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
