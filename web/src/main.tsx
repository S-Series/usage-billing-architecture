import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import Root from "./Root";
import ErrorBoundary from "./ErrorBoundary";
// 글꼴은 화면에 나온 글자가 든 조각만 받아 온다.
import "pretendard/dist/web/variable/pretendardvariable-dynamic-subset.css";
import "./styles.css";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <ErrorBoundary>
      <Root />
    </ErrorBoundary>
  </StrictMode>,
);
