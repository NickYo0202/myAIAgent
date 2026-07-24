#!/usr/bin/env sh
set -eu

embedding_model="${BGE_EMBEDDING_MODEL:-BAAI/bge-small-zh-v1.5}"
embedding_name="${BGE_EMBEDDING_SERVED_MODEL_NAME:-bge-small-zh-v1.5}"
rerank_model="${BGE_RERANK_MODEL:-BAAI/bge-reranker-base}"
rerank_name="${BGE_RERANK_SERVED_MODEL_NAME:-bge-reranker-base}"

AUTO_TRUNCATE=false MAX_CLIENT_BATCH_SIZE=32 text-embeddings-router \
  --model-id "${embedding_model}" \
  --served-model-name "${embedding_name}" \
  --port 80 &

embedding_pid="$!"

text-embeddings-router \
  --model-id "${rerank_model}" \
  --served-model-name "${rerank_name}" \
  --port 81 &

rerank_pid="$!"

trap 'kill "${embedding_pid}" "${rerank_pid}" 2>/dev/null || true' INT TERM
while kill -0 "${embedding_pid}" 2>/dev/null && kill -0 "${rerank_pid}" 2>/dev/null; do
  sleep 2
done

kill "${embedding_pid}" "${rerank_pid}" 2>/dev/null || true
wait "${embedding_pid}" 2>/dev/null || true
wait "${rerank_pid}" 2>/dev/null || true
exit 1
