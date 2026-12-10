import {
  ProviderDriverKind,
  ProviderInstanceId,
  type ResolvedKeybindingsConfig,
} from "@t3tools/contracts";
import { useState } from "react";
import { expect, it } from "vite-plus/test";
import { page, userEvent } from "vite-plus/test/browser";

import { act, render } from "../../../test/render";
import { deriveProviderInstanceEntries } from "../../providerInstances";
import { ModelPickerEffortContext } from "./ModelPickerContent";
import { ProviderModelPicker } from "./ProviderModelPicker";

const instanceId = ProviderInstanceId.make("codex");

const effortChoices = [
  { id: "low", label: "Low" },
  { id: "medium", label: "Medium" },
  { id: "high", label: "High" },
];

function EffortScope(props: { children: React.ReactNode }) {
  const [levels, setLevels] = useState<Record<string, string>>({});
  return (
    <ModelPickerEffortContext
      value={{
        levelsFor: (_, model) => ({
          label: "Reasoning",
          choices: effortChoices,
          value: levels[model] ?? "medium",
        }),
        set: (_, model, level) => setLevels((current) => ({ ...current, [model]: level })),
      }}
    >
      <output aria-label="Effort levels">
        {Object.entries(levels)
          .map(([model, level]) => `${model}:${level}`)
          .join(" ")}
      </output>
      {props.children}
    </ModelPickerEffortContext>
  );
}

function Picker({ keybindings = [] }: { keybindings?: ResolvedKeybindingsConfig }) {
  const [model, setModel] = useState("original");
  return (
    <>
      <output aria-label="Selected model">{model}</output>
      <ProviderModelPicker
        environmentId={null}
        activeInstanceId={instanceId}
        model={model}
        lockedProvider={null}
        instanceEntries={deriveProviderInstanceEntries([
          {
            instanceId,
            driver: ProviderDriverKind.make("codex"),
            enabled: true,
            installed: true,
            version: null,
            status: "ready",
            auth: { status: "authenticated" },
            checkedAt: "2026-01-01T00:00:00.000Z",
            models: [],
            slashCommands: [],
            skills: [],
          },
        ])}
        keybindings={keybindings}
        modelOptionsByInstance={
          new Map([
            [
              instanceId,
              [
                { slug: "original", name: "Original model" },
                { slug: "target", name: "Target model" },
              ],
            ],
          ])
        }
        triggerAriaLabel="Choose model"
        onInstanceModelChange={(_, selected) => setModel(selected)}
      />
    </>
  );
}

it("keeps composition keys out of model selection and dismissal", async () => {
  await using screen = await render(<Picker />);
  await page.getByRole("button", { name: "Choose model" }).click();
  const search = page.getByPlaceholder("Search models...");
  await search.fill("Target");
  await expect.element(page.getByRole("option", { name: /Target model/ })).toBeVisible();

  for (const nativeEvent of [{ isComposing: true }, { keyCode: 229 }]) {
    for (const key of ["Enter", "Escape"]) {
      const event = new KeyboardEvent("keydown", {
        key,
        ...nativeEvent,
        bubbles: true,
        cancelable: true,
      });
      await act(() => search.element().dispatchEvent(event));
      expect(event.defaultPrevented).toBe(false);
      await expect.element(search).toBeVisible();
      await expect
        .element(screen.getByRole("status", { name: "Selected model" }))
        .toHaveTextContent("original");
    }
  }

  await userEvent.keyboard("{Enter}");
  await expect.element(search).not.toBeInTheDocument();
  await expect
    .element(screen.getByRole("status", { name: "Selected model" }))
    .toHaveTextContent("target");
  await page.getByRole("button", { name: "Choose model" }).click();
  await expect.element(search).toBeVisible();
  await userEvent.keyboard("{Escape}");
  await expect.element(search).not.toBeInTheDocument();
});

it("sets a model's effort from its row before picking it", async () => {
  await using screen = await render(
    <EffortScope>
      <Picker />
    </EffortScope>,
  );
  const selected = screen.getByRole("status", { name: "Selected model" });
  const levels = screen.getByRole("status", { name: "Effort levels" });
  await page.getByRole("button", { name: "Choose model" }).click();
  const search = page.getByPlaceholder("Search models...");
  await expect.element(search).toHaveFocus();

  await userEvent.keyboard("{ArrowDown}");
  await expect
    .element(page.getByRole("option", { name: /Target model/ }))
    .toHaveAttribute("data-highlighted");
  await userEvent.keyboard("{ArrowRight}");
  await expect.element(levels).toHaveTextContent("target:high");
  await expect.element(selected).toHaveTextContent("original");
  await userEvent.keyboard("{ArrowRight}");
  await expect.element(levels).toHaveTextContent("target:high");
  await userEvent.keyboard("{Enter}");
  await expect.element(selected).toHaveTextContent("target");

  await page.getByRole("button", { name: "Choose model" }).click();
  const original = page.getByRole("option", { name: /Original model/ });
  await userEvent.hover(original);
  await userEvent.click(
    original.getByRole("group", { name: /Reasoning/ }).getByRole("button", { name: "Low" }),
  );
  await expect.element(levels).toHaveTextContent("target:high original:low");
  await expect.element(selected).toHaveTextContent("original");
});
