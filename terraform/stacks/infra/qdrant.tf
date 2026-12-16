locals {
  qdrant_url = var.qdrant_url

  # The key is handed to each provisioner in its environment and to curl as a config on
  # stdin (-K -), so it is in neither the rendered command nor the process list. A
  # sensitive value here makes tofu suppress the provisioner's output. Each script runs
  # without `set -e`, so only its last curl decides the provisioner's exit status.
  qdrant_env = { QDRANT_API_KEY = var.qdrant_api_key }

  # Vector config for main document collection (qwen3-embed:0.6b:4bit → 1024 dims)
  documents_config = {
    vectors           = { size = 1024, distance = "Cosine" }
    hnsw_config       = { m = 16, ef_construct = 100 }
    optimizers_config = { indexing_threshold = 10000 }
  }

  # Semantic cache collection — same embedding model
  response_cache_config = {
    vectors     = { size = 1024, distance = "Cosine" }
    hnsw_config = { m = 16, ef_construct = 100 }
  }
}

resource "terraform_data" "qdrant_documents" {
  triggers_replace = sha256(jsonencode(local.documents_config))

  provisioner "local-exec" {
    environment = local.qdrant_env
    command     = <<-EOT
      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/documents" \
        -H "Content-Type: application/json" \
        -d '${jsonencode(local.documents_config)}'

      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/documents/index" \
        -H "Content-Type: application/json" \
        -d '{"field_name": "tenant_id", "field_schema": "keyword"}'

      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/documents/index" \
        -H "Content-Type: application/json" \
        -d '{"field_name": "document_type", "field_schema": "keyword"}'

      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/documents/index" \
        -H "Content-Type: application/json" \
        -d '{"field_name": "allowed_roles", "field_schema": "keyword"}'

      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/documents/index" \
        -H "Content-Type: application/json" \
        -d '{"field_name": "allowed_users", "field_schema": "keyword"}'
    EOT
  }
}

resource "terraform_data" "qdrant_response_cache" {
  triggers_replace = sha256(jsonencode(local.response_cache_config))

  provisioner "local-exec" {
    environment = local.qdrant_env
    command     = <<-EOT
      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/response_cache" \
        -H "Content-Type: application/json" \
        -d '${jsonencode(local.response_cache_config)}'

      printf 'header = "api-key: %s"\n' "$QDRANT_API_KEY" | curl -sf -K - -X PUT "${local.qdrant_url}/collections/response_cache/index" \
        -H "Content-Type: application/json" \
        -d '{"field_name": "tenant_id", "field_schema": "keyword"}'
    EOT
  }
}
