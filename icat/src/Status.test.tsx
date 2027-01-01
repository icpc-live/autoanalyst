// @vitest-environment jsdom
import { render } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import status from "../../api/src/test/resources/contracts/v1/status.json";
import { Status, WorkerStatus } from "./Contest";
import { MantineProvider } from "@mantine/core";
import workers from "../../api/src/test/resources/contracts/v1/workers.json";
it("renders the packaged status fixture before activation", () => {
  const view = render(<Status data={status} />);
  expect(view.getByText("Connected")).toBeTruthy();
  expect(view.getByText("Waiting for activation")).toBeTruthy();
});

it("distinguishes missing owners, stale heartbeats and a durable checkpoint gap", () => {
  vi.stubGlobal("matchMedia", () => ({
    matches: false,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
  const session = {
    ...workers.sessions[0]!,
    heartbeatOverdue: true,
    receivedThrough: 5,
    generationId: 2,
    progress: {
      generationId: 2,
      headSequence: 5,
      committedThrough: 2,
      lag: 3,
      incomplete: [{ fromSequence: 3, throughSequence: 3 }],
    },
  };
  const view = render(
    <MantineProvider>
      <WorkerStatus
        directory={{ requiredWorkers: ["main", "other"], sessions: [session] }}
      />
    </MantineProvider>,
  );
  expect(view.getByText(/Missing required workers · other/)).toBeTruthy();
  expect(view.getByText(/Heartbeat overdue/)).toBeTruthy();
  expect(
    view.getByText(/Committed 2 of 5 · Lag 3 · First incomplete range 3–3/),
  ).toBeTruthy();
  view.unmount();
  vi.unstubAllGlobals();
});
