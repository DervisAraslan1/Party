FROM node:22-alpine
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund && npm cache clean --force
COPY main.js ./
COPY public ./public
ENV NODE_ENV=production PORT=8790 PUBLIC_DIR=/app/public
USER node
EXPOSE 8790
HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO- http://127.0.0.1:8790/health >/dev/null || exit 1
CMD ["node", "main.js"]
