"""Verify an actual stdio handshake and safe calls without market access."""
import asyncio
from pathlib import Path
import sys
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


async def main():
    params = StdioServerParameters(command=sys.executable,
                                   args=["-B", str(Path(__file__).with_name("server.py"))])
    async with stdio_client(params) as (reader, writer):
        async with ClientSession(reader, writer) as session:
            await session.initialize()
            tools = (await session.list_tools()).tools
            assert len(tools) == 11 and all(t.annotations.readOnlyHint for t in tools)
            result = await session.call_tool("get_watchlist", {})
            assert not result.isError and result.structuredContent["symbols"]
            print(len(tools), "read-only tools;", len(result.structuredContent["symbols"]), "symbols")
            for name, args in [("place_order", {}), ("get_price", {"ticker":"../trade"}),
                               ("get_adx", {"ticker":"SPY","timeframe":"../trade"})]:
                assert (await session.call_tool(name, args)).isError
            print("Rejected unsupported tool and malformed inputs")


if __name__ == "__main__":
    asyncio.run(main())
