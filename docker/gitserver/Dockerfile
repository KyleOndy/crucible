FROM debian:bookworm-slim
RUN apt-get update -qq && \
    apt-get install -y --no-install-recommends git && \
    rm -rf /var/lib/apt/lists/*
ENTRYPOINT ["git"]
