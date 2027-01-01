import { create } from "zustand";
import { persist } from "zustand/middleware";

export const preferences = create<{ author: string }>()(
  persist(() => ({ author: "" }), { name: "icat-preferences", version: 1 }),
);
