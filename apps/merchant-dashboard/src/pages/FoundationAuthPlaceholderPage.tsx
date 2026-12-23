import { Link } from "react-router";
import { Button, EmptyState } from "@commerceos/ui";

export function FoundationAuthPlaceholderPage({
  title,
  description,
}: {
  readonly title: string;
  readonly description: string;
}) {
  return (
    <div className="flex min-h-screen items-center justify-center bg-canvas p-6">
      <div className="w-full max-w-md">
        <EmptyState
          title={title}
          description={description}
          action={
            <Button asChild variant="outline" size="md">
              <Link to="/">Return to workspace</Link>
            </Button>
          }
        />
      </div>
    </div>
  );
}
