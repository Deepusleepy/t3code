import {
  ProviderDriverKind,
  ProviderInstanceId,
  type ProviderOptionSelection,
  type RuntimeMode,
  type ServerProviderModel,
} from "@t3tools/contracts";
import { createModelCapabilities } from "@t3tools/shared/model";
import { useState } from "react";
import { expect, it } from "vite-plus/test";
import { page, userEvent } from "vite-plus/test/browser";

import "~/index.css";

import { render } from "../../../test/render";
import {
  ComposerEffortSection,
  ComposerPickerFooter,
  describeComposerEffort,
} from "./ComposerModelEffort";
import { resolveRuntimeModeOption, runtimeModeOptions } from "./runtimeModeConfig";
import type { TraitsSelectionInput } from "./TraitsPicker";

// Shaped like Devin over ACP: its session mode comes first, and its reasoning id is its own.
const models: ReadonlyArray<ServerProviderModel> = [
  {
    slug: "fusion",
    name: "Fusion (Claude Opus 5.5 Medium + SWE-2 High)",
    isCustom: false,
    capabilities: createModelCapabilities({
      optionDescriptors: [
        {
          id: "mode",
          label: "Session Mode",
          type: "select",
          currentValue: "bypass",
          options: [
            { id: "code", label: "Code" },
            { id: "plan", label: "Plan" },
            { id: "bypass", label: "Bypass Permissions" },
          ],
        },
        {
          id: "thought_level",
          label: "Thinking",
          type: "select",
          role: "reasoning",
          currentValue: "medium",
          options: [
            { id: "low", label: "Low" },
            { id: "medium", label: "Medium" },
            { id: "high", label: "High" },
          ],
        },
        {
          id: "speed",
          label: "Speed",
          type: "select",
          currentValue: "standard",
          options: [
            { id: "standard", label: "Standard" },
            { id: "fast", label: "Fast" },
          ],
        },
        { id: "auto_approve", label: "Auto-approve tools", type: "boolean", currentValue: false },
      ],
    }),
  },
];

// Shaped like Codex with Fast as the configured tier and a login without the standard program.
const codexModels: ReadonlyArray<ServerProviderModel> = [
  {
    slug: "fusion",
    name: "GPT-6.2 Sol",
    isCustom: false,
    capabilities: createModelCapabilities({
      optionDescriptors: [
        {
          id: "reasoningEffort",
          label: "Reasoning",
          type: "select",
          currentValue: "high",
          options: [{ id: "high", label: "High", isDefault: true }],
        },
        {
          id: "serviceTier",
          label: "Service Tier",
          type: "select",
          currentValue: "fast",
          options: [
            { id: "default", label: "Standard" },
            { id: "fast", label: "Fast", isDefault: true },
            { id: "ultrafast", label: "Ultrafast" },
          ],
        },
        {
          id: "cyberAccessProgram",
          label: "Cyber Access",
          type: "select",
          currentValue: "daybreakBlue",
          options: [
            { id: "standard", label: "Standard" },
            { id: "daybreakBlue", label: "Daybreak Blue", isDefault: true },
          ],
        },
      ],
    }),
  },
];

function traitsInput(
  catalog: ReadonlyArray<ServerProviderModel>,
  modelOptions: ReadonlyArray<ProviderOptionSelection>,
  onModelOptionsChange: (next: ReadonlyArray<ProviderOptionSelection> | undefined) => void,
): TraitsSelectionInput {
  return {
    provider: ProviderDriverKind.make("acpRegistry"),
    instanceId: ProviderInstanceId.make("devin"),
    models: catalog,
    model: "fusion",
    modelOptions,
    onModelOptionsChange,
  };
}

function Picker(props: { catalog?: ReadonlyArray<ServerProviderModel> }) {
  const [options, setOptions] = useState<ReadonlyArray<ProviderOptionSelection>>([]);
  const [mode, setMode] = useState<RuntimeMode>("full-access");
  const traits = traitsInput(props.catalog ?? models, options, (next) => setOptions(next ?? []));
  return (
    <>
      <ComposerEffortSection traits={traits} />
      <ComposerPickerFooter
        traits={traits}
        runtimeMode={mode}
        runtimeModeOptions={runtimeModeOptions.map((option) => resolveRuntimeModeOption(option))}
        onRuntimeModeChange={setMode}
      />
      <p role="status">{describeComposerEffort(traits, "bars", "sm").suffix}</p>
    </>
  );
}

it("puts an agent's reasoning on the slider and its other options in the footer", async () => {
  await using screen = await render(<Picker />, { router: false }); // no routes involved
  const status = screen.getByRole("status");
  expect(status.element().querySelector("[data-composer-effort-glyph]")).not.toBeNull();
  await expect.element(status).toHaveTextContent("");

  const slider = screen.getByRole("slider", { name: "Thinking" });
  await expect.element(slider).toHaveAttribute("aria-valuetext", "Medium");
  const knob = slider.element().parentElement!;
  const knobBox = knob.getBoundingClientRect();
  const trackBox = knob.parentElement!.parentElement!.getBoundingClientRect();
  expect(knobBox.top + knobBox.height / 2).toBeCloseTo(trackBox.top + trackBox.height / 2, 0);
  await userEvent.tab();
  await expect.element(slider).toHaveFocus();
  await userEvent.keyboard("{ArrowRight}");
  await expect.element(slider).toHaveAttribute("aria-valuetext", "High");
  await userEvent.keyboard("{ArrowRight}");
  await expect.element(slider).toHaveAttribute("aria-valuetext", "High");
  await userEvent.keyboard("{Home}");
  await expect.element(slider).toHaveAttribute("aria-valuetext", "Low");
  await userEvent.keyboard("{End}");
  await expect.element(slider).toHaveAttribute("aria-valuetext", "High");
  await userEvent.click(screen.getByRole("button", { name: "Low" }));
  await expect.element(slider).toHaveAttribute("aria-valuetext", "Low");

  const fast = screen.getByRole("button", { name: "Fast" });
  await expect.element(fast).toHaveAttribute("aria-pressed", "false");
  await userEvent.click(fast);
  await expect.element(fast).toHaveAttribute("aria-pressed", "true");

  const autoApprove = screen.getByRole("button", { name: "Auto-approve tools" });
  await userEvent.click(autoApprove);
  await expect.element(autoApprove).toHaveAttribute("aria-pressed", "true");

  await userEvent.click(screen.getByRole("button", { name: "Session Mode: Bypass Permissions" }));
  await userEvent.click(page.getByRole("menuitemradio", { name: "Plan" }));
  await expect
    .element(screen.getByRole("button", { name: "Session Mode: Plan" }))
    .toBeInTheDocument();
  await expect.element(page.getByRole("menuitemradio")).not.toBeInTheDocument();
});

it("shows tiers and programs a provider configured as its default", async () => {
  await using screen = await render(<Picker catalog={codexModels} />, { router: false }); // no routes involved
  await expect.element(screen.getByRole("slider")).not.toBeInTheDocument();

  const fast = screen.getByRole("button", { name: "Fast" });
  await expect.element(fast).toHaveAttribute("aria-pressed", "true");
  await userEvent.click(fast);
  await expect.element(fast).toHaveAttribute("aria-pressed", "false");
  await expect
    .element(screen.getByRole("button", { name: "Ultrafast" }))
    .toHaveAttribute("aria-pressed", "false");

  await expect
    .element(screen.getByRole("button", { name: "Cyber Access: Daybreak Blue" }))
    .toHaveTextContent("CyberDaybreak Blue");
});
