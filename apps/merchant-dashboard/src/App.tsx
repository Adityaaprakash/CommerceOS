import { AppProviders } from "./app/providers/AppProviders";
import { AppRouter } from "./app/routing/AppRouter";

export function App() {
  return (
    <AppProviders>
      <AppRouter />
    </AppProviders>
  );
}
