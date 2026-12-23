# 화면을 정적 파일로 빌드해 내보낸다. 개발 서버가 아니다.
# 문서 메뉴가 저장소의 README.md 와 docs/ 를 읽으므로 빌드 위치(context)는 저장소 맨 위 폴더다:
#   docker build -f web/Dockerfile --build-arg VITE_API_URL=https://서버주소 .
FROM node:24-alpine AS build
WORKDIR /repo
COPY web/package.json web/package-lock.json web/
RUN cd web && npm ci
COPY README.md ./
COPY docs docs
COPY web web
# 화면이 부를 서버 주소. 비우면 화면과 같은 주소의 /v1 을 부른다.
ARG VITE_API_URL=
ENV VITE_API_URL=$VITE_API_URL
RUN cd web && npm run build

FROM caddy:2-alpine
COPY --from=build /repo/web/dist /srv
# 주소는 #/ 뒤에서 나뉘므로 다시 쓰기 규칙이 필요 없다.
CMD ["sh", "-c", "caddy file-server --root /srv --listen :${PORT:-8080}"]
