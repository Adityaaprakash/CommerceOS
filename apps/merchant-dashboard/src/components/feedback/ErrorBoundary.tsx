import * as React from "react";
import { Button, ErrorState } from "@commerceos/ui";

export interface AppErrorBoundaryProps {
  readonly children: React.ReactNode;
}

interface AppErrorBoundaryState {
  readonly hasError: boolean;
}

export class AppErrorBoundary extends React.Component<
  AppErrorBoundaryProps,
  AppErrorBoundaryState
> {
  override state: AppErrorBoundaryState = { hasError: false };

  static getDerivedStateFromError(): AppErrorBoundaryState {
    return { hasError: true };
  }

  override componentDidCatch(_error: Error, _errorInfo: React.ErrorInfo): void {
    // Intentionally suppress stack traces, sensitive state, and raw payloads in client logs.
  }

  private handleReload = (): void => {
    this.setState({ hasError: false });
    if (typeof window !== "undefined") {
      window.location.reload();
    }
  };

  override render(): React.ReactNode {
    if (this.state.hasError) {
      return (
        <div className="flex min-h-screen items-center justify-center bg-canvas p-6">
          <div className="w-full max-w-lg">
            <ErrorState
              title="Something went wrong"
              description="An unexpected interface error occurred. Reload the page to continue working safely."
              action={
                <Button variant="primary" size="md" onClick={this.handleReload}>
                  Reload page
                </Button>
              }
            />
          </div>
        </div>
      );
    }

    return this.props.children;
  }
}
