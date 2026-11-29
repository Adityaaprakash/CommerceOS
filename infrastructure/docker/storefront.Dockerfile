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

RUN pnpm install --frozen-lockfile --filter @commerceos/storefront...

COPY packages/ packages/
COPY apps/storefront/ apps/storefront/

RUN pnpm --filter @commerceos/storefront build

FROM node:22.18.0-alpine AS runtime
RUN apk upgrade --no-cache \
    && rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack \
        /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack /opt/yarn* \
    && addgroup -g 1001 -S nodejs \
    && adduser -S nextjs -u 1001 -G nodejs
WORKDIR /app

ENV NODE_ENV=production
ENV PORT=3000
ENV HOSTNAME=0.0.0.0

COPY --from=build --chown=nextjs:nodejs /workspace/apps/storefront/.next/standalone ./
COPY --from=build --chown=nextjs:nodejs /workspace/apps/storefront/.next/static ./apps/storefront/.next/static

USER 1001
EXPOSE 3000

CMD ["node", "apps/storefront/server.js"]
