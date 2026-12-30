# 后端 + 前端打包成一个可执行 jar（前端静态资源打进 jar，所以只暴露 8080 一个端口）。
#
# 三个阶段：
#   1. node    —— 构建前端（Vite）
#   2. maven   —— 编译后端，并把前端产物放进 resources/static
#   3. runtime —— 只要一个 JRE，镜像小很多
#
# 说明：-DskipTests 是有意的。测试需要 Testcontainers（要 docker-in-docker），
# 不适合在构建镜像时跑；CI 里单独跑 scripts/verify.sh。

FROM node:22-slim AS frontend
WORKDIR /ui
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /build
# 先拉依赖，单独一层便于缓存
COPY backend/pom.xml ./
RUN mvn -B -q dependency:go-offline || true
COPY backend/src ./src
COPY contracts/memory-equivalence.json contracts/agent-budget.json /contracts/
COPY --from=frontend /ui/dist ./src/main/resources/static
RUN mvn -B -q -DskipTests package && \
    cp target/*.jar /build/app.jar

FROM eclipse-temurin:21-jre
# curl 只为健康检查（镜像基础层是 Ubuntu，但没有 curl）
RUN apt-get update && apt-get install -y --no-install-recommends curl     && rm -rf /var/lib/apt/lists/*
WORKDIR /app
# 非 root 运行
RUN useradd -m -u 10002 app && mkdir -p /app && chown -R app:app /app
COPY --from=backend /build/app.jar /app/app.jar
USER app

EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=8 \
    CMD ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:8080/api/health"]

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
