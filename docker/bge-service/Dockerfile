FROM ghcr.io/huggingface/text-embeddings-inference:cpu-arm64-latest

COPY start-bge-service.sh /usr/local/bin/start-bge-service.sh

ENTRYPOINT ["/bin/sh", "/usr/local/bin/start-bge-service.sh"]
