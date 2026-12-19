# ingestion-service

Document ingestion pipeline: Docling parse → domain classify → BM25 + Ollama embed → Qdrant index → PG chunks.

Documents are ingested from the `documents.ready` Redis stream only (`stream_worker.py`). Every entry names its run (`attemptId`); chunk rows and vector points belong to that run ([vector-store contract](../../docs/contracts/vector-store.md)).
