import { Component, type ErrorInfo, type ReactNode } from "react";

/**
 * 화면을 그리다가 오류가 나면 화면 전체가 하얗게 비는 대신 무슨 일인지 알려 준다.
 * 서버가 화면보다 예전 버전이라 화면이 기대한 값을 주지 않을 때가 대표적이다.
 * 몇 초 뒤에 스스로 다시 그려 보므로, 서버가 다시 켜지면 그대로 돌아온다.
 */
export default class ErrorBoundary extends Component<{ children: ReactNode }, { error: Error | null }> {
  state: { error: Error | null } = { error: null };
  private timer: number | undefined;

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("화면을 그리다가 오류가 났습니다", error, info.componentStack);
    window.clearTimeout(this.timer);
    this.timer = window.setTimeout(() => this.setState({ error: null }), 3000);
  }

  componentWillUnmount() {
    window.clearTimeout(this.timer);
  }

  render() {
    if (this.state.error === null) return this.props.children;
    return (
      <main>
        <section className="card">
          <h2>화면을 그리다가 오류가 났습니다</h2>
          <p className="muted">
            서버가 다시 켜지는 중이거나, 서버와 화면의 버전이 서로 다를 수 있습니다. 3초마다 다시 그려 봅니다.
          </p>
          <p className="warn-text">{this.state.error.message}</p>
          <div className="buttons">
            <button onClick={() => window.location.reload()}>새로 고침</button>
          </div>
        </section>
      </main>
    );
  }
}
