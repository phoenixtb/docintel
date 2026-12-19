# Build stage — compile SvelteKit static output
FROM node:22-alpine AS build

WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci

COPY . .
# The headers are computed from the page just built: its inline script is admitted by hash.
RUN npm run build && node csp.mjs build > security-headers.conf

# Production stage — lightweight nginx to serve the static SPA
FROM nginx:alpine

# OS package fixes reach Alpine's index before the base image is rebuilt, so the
# packages are upgraded here. The layer is cached like any other: a new value of
# OS_PACKAGES_AS_OF (CI passes the ISO week) or `docker compose build --no-cache`
# runs it again.
ARG OS_PACKAGES_AS_OF=unset
RUN apk upgrade --no-cache

COPY --from=build /app/build /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/security-headers.conf /etc/nginx/security-headers.conf
COPY docker-entrypoint.sh /docker-entrypoint.sh
RUN chmod +x /docker-entrypoint.sh

EXPOSE 3001

ENTRYPOINT ["/docker-entrypoint.sh"]
CMD ["nginx", "-g", "daemon off;"]
