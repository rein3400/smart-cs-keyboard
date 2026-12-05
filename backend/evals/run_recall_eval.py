"""Standalone 100-query Recall@3 & latency evaluation gate for CI and local QA."""
from __future__ import annotations

import asyncio
import json
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))


async def main() -> int:
    import os

    with tempfile.TemporaryDirectory() as tmp:
        os.environ["APP_ENV"] = "eval"
        os.environ["DATABASE_URL"] = f"sqlite+aiosqlite:///{Path(tmp, 'eval.db').as_posix()}"
        os.environ["EMBEDDING_PROVIDER"] = "local_hash"

        from app.config import get_settings
        from app.db import get_session_factory, init_db, reset_engine
        from app.faq.search import recall_faqs
        from app.models import Brand
        from sqlalchemy import select

        get_settings.cache_clear()
        await reset_engine()
        await init_db()

        cases = json.loads((ROOT / "evals" / "benchmark_queries_id.json").read_text(encoding="utf-8"))
        async with get_session_factory()() as session:
            brand = (await session.execute(select(Brand))).scalars().first()
            assert brand is not None

            hits1, hits3 = 0, 0
            latencies: list[int] = []
            misses = []
            for c in cases:
                cands, lat_ms = await recall_faqs(session, brand.id, c["query"], top_k=3)
                latencies.append(lat_ms)
                shortcuts = [x.shortcut for x in cands]
                if shortcuts and shortcuts[0] == c["expected_shortcut"]:
                    hits1 += 1
                if c["expected_shortcut"] in shortcuts:
                    hits3 += 1
                else:
                    misses.append((c["query"], c["expected_shortcut"], shortcuts))

        latencies.sort()
        p50 = latencies[len(latencies) // 2]
        p95 = latencies[int(0.95 * len(latencies))]
        r1 = hits1 / len(cases)
        r3 = hits3 / len(cases)
        print(f"EVAL CASES : {len(cases)}")
        print(f"RECALL@1   : {r1:.1%} ({hits1}/{len(cases)})")
        print(f"RECALL@3   : {r3:.1%} ({hits3}/{len(cases)})")
        print(f"LATENCY    : p50={p50}ms p95={p95}ms max={max(latencies)}ms")
        if misses:
            print("MISSES:")
            for q, exp, got in misses[:10]:
                print(f"  query={q!r} expected={exp} got={got}")
        await reset_engine()
        return 0 if (r3 >= 0.90 and p95 < 250) else 1


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
