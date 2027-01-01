FROM node:22-alpine

RUN apk add --no-cache ffmpeg

WORKDIR /app

COPY package.json ./
RUN npm install --omit=dev

COPY src ./src

ENV NODE_ENV=production \
    NEXUS_BIND_ADDR=0.0.0.0:8765 \
    DATA_DIR=/data

VOLUME ["/data"]
EXPOSE 8765

CMD ["node", "src/index.js"]
