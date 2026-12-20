"""
Async utilities shared across RAGService and API handlers.
"""

import asyncio
import contextvars
from collections.abc import Callable


async def _run_db[T](fn: Callable[[], T]) -> T:
    """Run a synchronous DB call in the default executor, preserving contextvars for RLS."""
    ctx = contextvars.copy_context()
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, ctx.run, fn)
