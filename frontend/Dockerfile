FROM node:20-alpine AS builder
WORKDIR /app

COPY package*.json ./
RUN npm ci

COPY . .
RUN npm run build

FROM nginx:1.27-alpine
COPY docker/nginx.docker.conf /etc/nginx/nginx.conf
COPY --from=builder /app/html/dist /usr/share/nginx/html/dist
COPY --from=builder /app/html/hmdp/imgs /usr/share/nginx/html/hmdp/imgs

EXPOSE 8080
CMD ["nginx", "-g", "daemon off;"]
