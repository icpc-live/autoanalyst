import { useLayoutEffect, useRef, type ReactNode } from "react";
import { useLocation } from "react-router-dom";
import css from "./App.module.css";

// An item anchor preserves a reader's place when newer messages arrive above it.
export function Reading({
  children,
  panel,
}: {
  children: ReactNode;
  panel?: string;
}) {
  const { pathname, search } = useLocation();
  const key = "icat-scroll-" + (panel ?? pathname + search);
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const box = ref.current!;
    const saved = sessionStorage.getItem(key);
    if (!saved) {
      box.scrollTop = 0;
      return;
    }
    const { top, anchor, offset } = JSON.parse(saved);
    const node =
      anchor &&
      box.querySelector<HTMLElement>(
        '[data-anchor="' + CSS.escape(anchor) + '"]',
      );
    box.scrollTop = node ? node.offsetTop - offset : top;
  });
  function remember() {
    const box = ref.current!;
    const anchor = box.scrollTop
      ? [...box.querySelectorAll<HTMLElement>("[data-anchor]")].find(
          (el) => el.offsetTop + el.offsetHeight > box.scrollTop,
        )
      : null;
    sessionStorage.setItem(
      key,
      JSON.stringify({
        top: box.scrollTop,
        anchor: anchor?.dataset.anchor,
        offset: anchor ? anchor.offsetTop - box.scrollTop : 0,
      }),
    );
  }
  return (
    <div
      data-testid="reading"
      className={css.reading}
      ref={ref}
      onScroll={remember}
    >
      {children}
    </div>
  );
}
