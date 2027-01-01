// @vitest-environment jsdom
import { render } from "@testing-library/react";
import { expect, it } from "vitest";
import { MemoryRouter } from "react-router-dom";
import { Data, type Live } from "./live";
import { Board } from "./Results";
import board from "../../api/src/test/resources/contracts/v1/scoreboard.json";

it("preserves ranks, penalties and attempts from the official snapshot when filtered", () => {
  const data = {
    board,
    root: "/",
    view: {
      contest: {
        teams: [
          { id: "1", name: "Owls" },
          { id: "2", name: "Foxes" },
        ],
        organizations: [],
        problems: [{ id: "bridges", label: "A" }],
      },
    },
  } as unknown as Live;
  const tree = (search: string) => (
    <MemoryRouter>
      <Data.Provider value={data}>
        <Board search={search} />
      </Data.Provider>
    </MemoryRouter>
  );
  const screen = render(tree(""));
  expect(screen.getAllByRole("row").map((r) => r.textContent)).toEqual([
    expect.anything(),
    expect.stringContaining("1217AC · First1 attempt"),
    expect.stringContaining("21132AC2 attempts"),
  ]);
  screen.rerender(tree("Owls"));
  expect(screen.getAllByRole("row")[1]?.firstChild?.textContent).toBe("2");
});
