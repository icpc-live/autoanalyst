// @vitest-environment jsdom
import { render } from "@testing-library/react";
import { expect, it } from "vitest";
import status from "../../api/src/test/resources/contracts/v1/status.json";
import { Status } from "./Contest";
it("renders the packaged status fixture before activation", () => {
  const view = render(<Status data={status} />);
  expect(view.getByText("Connected")).toBeTruthy();
  expect(view.getByText("Waiting for activation")).toBeTruthy();
});
