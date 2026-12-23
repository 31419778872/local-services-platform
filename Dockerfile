FROM maven:3.9-eclipse-temurin-8 AS builder
WORKDIR /build

# 阿里云 Maven 镜像加速（服务器在海外可删掉下一行）
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 先拷 pom 预热依赖缓存，后续改代码重构建不用重新下载依赖
COPY pom.xml .
RUN mvn -B -q dependency:go-offline || true

COPY src ./src
RUN mvn -B -DskipTests package

# ---------- 阶段2：运行 ----------
FROM eclipse-temurin:8-jre-alpine
WORKDIR /app
RUN mkdir -p /app/logs /app/imgs

COPY --from=builder /build/target/farm-groupbuy-0.0.1-SNAPSHOT.jar app.jar

EXPOSE 8083
# JAVA_OPTS 由 docker-compose 传入；exec 让 java 成为 PID 1，docker stop 可优雅停机
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
