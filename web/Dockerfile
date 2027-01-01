# Compila React con Node y lo sirve con nginx, que además pasa /api/admin a la API.
FROM node:24-alpine AS compilacion
WORKDIR /src
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM nginx:1.28-alpine
ENV WEB_ESCUCHA=127.0.0.1 WEB_PUERTO=8088 API_HOST=127.0.0.1 API_PUERTO=8080
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=compilacion /src/dist /usr/share/nginx/html
