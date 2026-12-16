"""Relay for step C8: the app is built for http://localhost:10002 and this forwards to the test server on 10001.
Stopping it (Ctrl+C, or kill its PID) cuts the server off for the app only: no root, and the server itself keeps running.
`nmcli networking off` would not do: localhost stays reachable. Usage: relay.py [--listen 10002] [--to localhost:10001]"""
import argparse, asyncio

async def pump(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data); await writer.drain()
    except OSError:
        pass
    finally:
        writer.close()

async def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--listen", type=int, default=10002); ap.add_argument("--to", default="localhost:10001")
    a = ap.parse_args(); host, port = a.to.rsplit(":", 1)
    async def handle(reader, writer):
        try:
            up_reader, up_writer = await asyncio.open_connection(host, int(port))
        except OSError:
            writer.close(); return
        await asyncio.gather(pump(reader, up_writer), pump(up_reader, writer))
    server = await asyncio.start_server(handle, "127.0.0.1", a.listen)
    print("relay localhost:%d -> %s" % (a.listen, a.to), flush=True)
    async with server: await server.serve_forever()

try: asyncio.run(main())
except KeyboardInterrupt: pass
