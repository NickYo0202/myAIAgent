# final-review-python-agent-boundary-report

## Root cause

- `docker/docker-compose.yml` 将 `python-agent` 的 `8100` 端口发布到宿主机，导致内部执行服务可被 Docker 外部直接访问。
- `docker/nginx/default.conf` 公开代理 `/python-agent/` 到 `python-agent:8100`，绕过了 Java `agent-service` 的 JWT、审计与用户边界。

## Changes

- 删除 `python-agent` 的宿主机端口映射，保留 Compose 内服务名访问，继续支持 `agent-service -> http://python-agent:8100`。
- 删除 Nginx 的 `/python-agent/` 公开路由，统一要求外部通过 `agent-service` 的公开 API 进入。
- 更新 README 和项目汇报文档，明确 Python Agent 是 `agent-service` 背后的内部执行服务，不是 Docker 对外公开端点。

## Verification

- `docker compose -f docker/docker-compose.yml config`
- `docker run --rm --add-host python-agent:127.0.0.1 --entrypoint nginx -v /Users/nickyo/Documents/AI_agent/docker/nginx/default.conf:/etc/nginx/conf.d/default.conf:ro nginx:1.27 -t`
- `rg "8100:8100|/python-agent/" docker/docker-compose.yml docker/nginx/default.conf README.md docs/project_report.md -n`
- `docker run --rm -v /Users/nickyo/Documents/AI_agent:/workspace -v /private/tmp/codex-m2:/root/.m2 -w /workspace maven:3.9-eclipse-temurin-17 mvn -pl agent-service -am test`
- `git diff --check -- docker/docker-compose.yml docker/nginx/default.conf README.md docs/project_report.md .superpowers/sdd/final-review-python-agent-boundary-report.md`
