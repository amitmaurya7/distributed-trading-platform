#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
rev=$(git rev-parse HEAD)
set --
if [ -n "${BUILD_CA:-}" ]; then
    set -- --secret "id=build_ca,src=$BUILD_CA" --secret "id=build_jks,src=${BUILD_JKS:?}"
fi
if [ -n "${BUILD_SETTINGS:-}" ]; then set -- "$@" --secret "id=maven_settings,src=$BUILD_SETTINGS"; fi
if [ -n "${BUILD_PROXY_HOST:-}" ]; then set -- "$@" --add-host "$BUILD_PROXY_HOST"; fi
for app in user-service account-service market-data-service portfolio-service order-service api-gateway matching-engine-service frontend; do
    file=java
    path=services/$app
    if [ "$app" = frontend ]; then file=web; path=frontend; fi
    docker build "$@" -f "infrastructure/images/$file.Dockerfile" \
        --label "org.opencontainers.image.revision=$rev" \
        --label "org.opencontainers.image.title=$app" \
        --label "org.opencontainers.image.version=$rev" \
        --label "org.opencontainers.image.source=https://github.com/amitmaurya7/distributed-trading-platform" \
        -t "dtp/$app:$rev" "$path"
done
