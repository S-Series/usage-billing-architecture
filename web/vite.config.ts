import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// 화면은 /v1 요청을 서버로 넘긴다. 서버 주소는 환경 변수로 바꿀 수 있다.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // 화면이 저장소의 README.md와 docs/를 그대로 읽는다.
    fs: { allow: [".."] },
    proxy: {
      "/v1": process.env.API_URL ?? "http://localhost:8080",
    },
  },
});
