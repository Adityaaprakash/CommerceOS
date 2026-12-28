# syntax=docker/dockerfile:1

FROM node:22.18.0-alpine AS build
WORKDIR /workspace

RUN corepack enable && corepack prepare pnpm@11.28.6 --activate

COPY package.json pnpm-lock.yaml pnpm-workspace.yaml tsconfig.base.json ./
COPY packages/ui/package.json packages/ui/
COPY packages/api-client/package.json packages/api-client/
COPY packages/validation/package.json packages/validation/
COPY apps/storefront/package.json apps/storefront/
COPY apps/merchant-dashboard/package.json apps/merchant-dashboard/
COPY apps/platform-admin/package.json apps/platform-admin/

RUN pnpm install --frozen-lockfile --filter @commerceos/merchant-dashboard...

COPY packages/ packages/
COPY apps/merchant-dashboard/ apps/merchant-dashboard/

ARG VITE_APP_ENV=production
ARG VITE_API_BASE_URL=/api/v1
ENV VITE_APP_ENV=${VITE_APP_ENV}
ENV VITE_API_BASE_URL=${VITE_API_BASE_URL}

RUN pnpm --filter @commerceos/merchant-dashboard build

# Use minimal nginx:1.30.9-alpine-slim (zero Go stdlib CVEs) running non-root UID 1001
# under cap_drop: [ALL] + no-new-privileges:true on unprivileged port 8080.
FROM nginx:1.30.9-alpine-slim AS runtime
RUN apk upgrade --no-cache \
    && addgroup -g 1001 -S commerceos \
    && adduser -S commerceos -u 1001 -G commerceos \
    && mkdir -p /srv/merchant /tmp/nginx_client_temp /tmp/nginx_proxy_temp \
        /tmp/nginx_fastcgi_temp /tmp/nginx_uwsgi_temp /tmp/nginx_scgi_temp \
    && chown -R commerceos:commerceos /srv/merchant /tmp/nginx_* /var/cache/nginx /var/log/nginx

COPY --from=build --chown=commerceos:commerceos /workspace/apps/merchant-dashboard/dist /srv/merchant
COPY --chown=commerceos:commerceos infrastructure/deployment/nginx-merchant-spa.conf /etc/nginx/nginx.conf

USER 1001
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
  CMD ["wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/healthz"]

CMD ["nginx", "-g", "daemon off;"]
