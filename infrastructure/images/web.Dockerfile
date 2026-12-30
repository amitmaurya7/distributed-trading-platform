FROM node:24.22.3-bookworm-slim@sha256:873f586f3794f52281bd039bf02c048a0be08fde619338f9941bad1eb6b34530 AS build
WORKDIR /web
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm \
    --mount=type=secret,id=build_ca \
    if [ -f /run/secrets/build_ca ]; then export NODE_EXTRA_CA_CERTS=/run/secrets/build_ca; fi; \
    npm ci --no-audit --no-fund
COPY index.html tsconfig.json vite.config.ts playwright.config.ts ./
COPY src src
COPY tests tests
RUN npm run build

FROM chainguard/nginx@sha256:e77ba3405712d434af88be59a7a689ecdbe010d33bb0c6105cd4b7d18e18fe2b
COPY --from=build /web/dist/ /srv/
COPY --chmod=0444 nginx.conf /etc/nginx/nginx.conf
USER 10001:10001
STOPSIGNAL SIGQUIT
ENTRYPOINT ["nginx","-e","stderr","-g","daemon off;"]
