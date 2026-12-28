import "@mantine/core/styles.css";
import { createRoot } from "react-dom/client";
import { MantineProvider, createTheme } from "@mantine/core";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { BrowserRouter, Route, Routes } from "react-router-dom";
import { Contest } from "./Contest";

const client = new QueryClient({
  defaultOptions: { queries: { retry: 1, refetchOnWindowFocus: false } },
});
const theme = createTheme({
  primaryColor: "indigo",
  fontFamily: "Inter, ui-sans-serif, system-ui, sans-serif",
});
createRoot(document.getElementById("root")!).render(
  <MantineProvider theme={theme} defaultColorScheme="auto">
    <QueryClientProvider client={client}>
      <BrowserRouter basename="/icat">
        <Routes>
          <Route path="/contests/:contestId/*" element={<Contest />} />
          <Route path="*" element={<p>Open a contest link to use iCAT.</p>} />
        </Routes>
      </BrowserRouter>
    </QueryClientProvider>
  </MantineProvider>,
);
