import { AppProviders, type AppProvidersProps } from "./app/providers/AppProviders";
import { AppRouter } from "./app/routing/AppRouter";

export type AppProps = Pick<AppProvidersProps, "config" | "queryClient" | "apiClient">;

export function App({ config, queryClient, apiClient }: AppProps) {
  return (
    <AppProviders config={config} queryClient={queryClient} apiClient={apiClient}>
      <AppRouter />
    </AppProviders>
  );
}
