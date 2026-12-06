# syntax=docker/dockerfile:1
FROM node:24-bookworm-slim AS frontend
WORKDIR /src
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM eclipse-temurin:21-jdk AS backend
WORKDIR /src
COPY backend/src/ ./src/
RUN javac -d build src/*.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=backend /src/build ./build
COPY --from=frontend /src/dist ./public
COPY backend/catalog/suggested-recipes.properties ./catalog/
ADD --checksum=sha256:9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881 --chmod=644 https://repo.maven.apache.org/maven2/org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar /app/lib/postgresql.jar
RUN chmod 755 /app/lib && chmod 644 /app/lib/postgresql.jar \
    && mkdir /app/data && chown 10001:10001 /app/data
USER 10001:10001
RUN test -r /app/lib/postgresql.jar
ENV PORT=8080 \
    PANNED_OUT_BIND_ADDRESS=0.0.0.0 \
    PANNED_OUT_FRONTEND_DIR=/app/public \
    PANNED_OUT_SECURE_COOKIES=true
EXPOSE 8080
CMD ["sh", "-c", "if [ -z \"${PANNED_OUT_JDBC_URL:-}\" ] && [ ! -w /app/data ]; then echo 'Storage directory is not writable' >&2; exit 1; fi; exec java -cp /app/build:/app/lib/postgresql.jar RecipeServer \"$PORT\" /app/data/recipes.properties"]
