"""Runs a command that reaches a proxy at 127.0.0.1:8899, though it has no network:
what arrives there goes to the Unix socket named first."""
import asyncio
import sys


async def pump(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        writer.write_eof()
    except OSError:
        writer.close()


async def main(socket, argv):
    async def connected(reader, writer):
        up_reader, up_writer = await asyncio.open_unix_connection(socket)
        await asyncio.gather(pump(reader, up_writer), pump(up_reader, writer))
        writer.close()
        up_writer.close()

    server = await asyncio.start_server(connected, "127.0.0.1", 8899)
    async with server:
        process = await asyncio.create_subprocess_exec(*argv)
        return await process.wait()


sys.exit(asyncio.run(main(sys.argv[1], sys.argv[2:])))
