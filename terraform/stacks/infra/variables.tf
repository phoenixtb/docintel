variable "qdrant_url" {
  description = "Qdrant base URL"
  default     = "http://localhost:6333"
}

variable "qdrant_api_key" {
  description = "Qdrant API key (QDRANT_API_KEY in .env); start.sh passes it as TF_VAR_qdrant_api_key"
  type        = string
  sensitive   = true

  validation {
    condition     = length(var.qdrant_api_key) > 0
    error_message = "qdrant_api_key must not be empty."
  }
}
