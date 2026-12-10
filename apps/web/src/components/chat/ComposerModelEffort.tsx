import {
  buildTraitsTriggerDisplay,
  getDescriptorStringValue,
  isReasoningControl,
  replaceDescriptorCurrentValue,
  selectableProviderOptionChoices,
} from "@t3tools/client-runtime/model-traits";
import type { ProviderInstanceId, ProviderOptionDescriptor, RuntimeMode } from "@t3tools/contracts";
import type { EffortDisplay } from "@t3tools/contracts/settings";
import {
  buildProviderOptionSelectionsFromDescriptors,
  getProviderOptionCurrentLabel,
  withImplicitFastModeDefault,
} from "@t3tools/shared/model";
import { msg, T, useGT, useMessages } from "gt-react";
import { Slider } from "@base-ui/react/slider";
import {
  BotIcon,
  BrainIcon,
  ChevronUpIcon,
  CodeIcon,
  FingerprintIcon,
  ListChecksIcon,
  type LucideIcon,
  MessageCircleQuestionIcon,
  ScrollTextIcon,
  ShieldOffIcon,
  SlidersHorizontalIcon,
  WorkflowIcon,
} from "lucide-react";
import { type CSSProperties, type ReactNode, use, useRef, useState } from "react";

import { useComposerDraftStore } from "~/composerDraftStore";
import { m, type MessageResolver } from "~/i18n/messages";
import type { ProviderInstanceEntry } from "~/providerInstances";
import { getProviderModelCapabilities } from "~/providerModels";
import { cn } from "~/lib/utils";
import {
  Menu,
  MenuGroup,
  MenuGroupLabel,
  MenuPopup,
  MenuRadioGroup,
  MenuRadioItem,
  MenuRadioItemIndicator,
  MenuTrigger,
} from "../ui/menu";
import type { ComposerControlSize } from "./ComposerControl";
import { ComposerPermissionsSection, type RuntimeModeOption } from "./ComposerFooterControls";
import { composerFloatingLayerProps, focusCheckedPermission } from "./composerEventScope";
import { EffortGlyph, FastBolt, resolveEffortGlyph } from "./EffortGlyph";
import { ModelPickerEffortContext, type ModelEffortLevels } from "./ModelPickerContent";
import { DockedPickerContext } from "./ProviderModelPicker";
import { ProviderInstanceIcon } from "./ProviderInstanceIcon";
import {
  getTraitsSectionVisibility,
  type TraitsSelectionInput,
  ULTRATHINK_IN_BODY_NOTE,
  useTraitsSelection,
} from "./TraitsPicker";
import { SharedTooltipTrigger } from "../ui/shared-tooltip";

type SelectDescriptor = Extract<ProviderOptionDescriptor, { type: "select" }>;
type BooleanDescriptor = Extract<ProviderOptionDescriptor, { type: "boolean" }>;

/** Speeds, Claude's Fast mode, and Ultracode sit in the footer, not the effort section. */
function splitSpeed(
  selects: ReadonlyArray<SelectDescriptor>,
  toggles: ReadonlyArray<BooleanDescriptor>,
) {
  const speedSelect =
    selects.find((descriptor) => descriptor.id === "serviceTier" || descriptor.id === "speed") ??
    null;
  const fastToggle = toggles.find((descriptor) => descriptor.id === "fastMode") ?? null;
  const ultracodeToggle = toggles.find((descriptor) => descriptor.id === "ultracode") ?? null;
  return {
    speedSelect,
    fastToggle,
    ultracodeToggle,
    otherSelects: selects.filter((descriptor) => descriptor !== speedSelect),
    otherToggles: toggles.filter(
      (descriptor) => descriptor !== fastToggle && descriptor !== ultracodeToggle,
    ),
  };
}

type PickerControl =
  | { kind: "select"; descriptor: SelectDescriptor }
  | { kind: "boolean"; descriptor: BooleanDescriptor };

/** The effort section shows the model's reasoning levels; other options sit in the footer. */
function pickerControls(
  selects: ReadonlyArray<SelectDescriptor>,
  toggles: ReadonlyArray<BooleanDescriptor>,
) {
  const { otherSelects, otherToggles } = splitSpeed(selects, toggles);
  const controls: ReadonlyArray<PickerControl> = [
    ...otherSelects.map((descriptor) => ({ kind: "select" as const, descriptor })),
    ...otherToggles.map((descriptor) => ({ kind: "boolean" as const, descriptor })),
  ];
  const effort = controls.find((control) => isReasoningControl(control.descriptor)) ?? null;
  return { effort, others: controls.filter((control) => control !== effort) };
}

/**
 * What the model trigger shows after the model name: the effort word (or bars, per the
 * Appearance setting), a bolt for Fast, a workflow icon for Ultracode, and other traits such as a
 * context window.
 */
export function describeComposerEffort(
  traits: TraitsSelectionInput | null,
  effortDisplay: EffortDisplay,
  size: ComposerControlSize,
  resolve: MessageResolver = m,
): { suffix: ReactNode; detail: string | null } {
  if (!traits) return { suffix: null, detail: null };
  const visibility = getTraitsSectionVisibility({ ...traits, resolve });
  if (!visibility.hasAnyControls) return { suffix: null, detail: null };
  const modelSelection =
    traits.instanceId && traits.model
      ? { instanceId: traits.instanceId, model: traits.model, options: traits.modelOptions ?? [] }
      : null;
  const primary = visibility.primarySelectDescriptor;
  const display = buildTraitsTriggerDisplay(
    {
      descriptors: visibility.descriptors,
      primarySelectDescriptorId: primary?.id ?? null,
      ultrathinkPromptControlled: visibility.ultrathinkPromptControlled,
      modelSelection,
      reportedModelSelection: traits.reportedModelSelection,
    },
    resolve,
  );
  // The same reasoning control the effort section shows, wherever the agent put it among its options.
  const reasoning =
    pickerControls(visibility.selectDescriptors, visibility.booleanDescriptors).effort
      ?.descriptor ?? null;
  const ultrathink = visibility.ultrathinkPromptControlled && reasoning === primary;
  const glyph =
    reasoning?.type === "select"
      ? resolveEffortGlyph(
          reasoning,
          ultrathink
            ? "ultrathink"
            : getDescriptorStringValue(reasoning, modelSelection, traits.reportedModelSelection),
        )
      : null;
  // Workflow levels such as Ultracode always show their name; the setting names every level.
  const word = glyph
    ? (glyph.special ?? (effortDisplay === "label" ? glyph.label : null))
    : !reasoning
      ? null
      : reasoning.type === "boolean"
        ? reasoning.currentValue === true
          ? resolve(msg`${{ option: reasoning.label }} On`)
          : resolve(msg`${{ option: reasoning.label }} Off`)
        : ultrathink
          ? "Ultrathink"
          : (getProviderOptionCurrentLabel(
              reasoning,
              modelSelection,
              traits.reportedModelSelection,
            ) ?? (reasoning.id === "thinking" ? reasoning.label : null));
  const fast = display.speedLabel === "Fast" || display.speedLabel === "Ultrafast";
  // Agent options such as modes live in the picker; the trigger adds only the context window.
  const contextWindow =
    visibility.contextWindowDescriptor &&
    getProviderOptionCurrentLabel(
      visibility.contextWindowDescriptor,
      modelSelection,
      traits.reportedModelSelection,
    );
  if (!word && !glyph && !fast && !display.ultracode && !contextWindow)
    return { suffix: null, detail: display.label };
  return {
    detail: display.label,
    suffix: (
      <span
        className={cn(
          "flex shrink-0 items-center gap-1.5 text-muted-foreground group-hover/model-trigger:text-foreground group-data-pressed/model-trigger:text-foreground group-data-popup-open/model-trigger:text-foreground",
          // A word space after the model name: the regular trigger's gap is wider than one.
          size === "sm" && "-ms-0.5",
        )}
      >
        {word ? (
          <span data-composer-control-label className="max-w-24 truncate">
            {word}
          </span>
        ) : glyph ? (
          <EffortGlyph count={glyph.count} filled={glyph.filled} size={size} />
        ) : null}
        {fast ? <FastBolt ultra={display.speedLabel === "Ultrafast"} /> : null}
        {display.ultracode ? (
          <WorkflowIcon aria-hidden="true" data-composer-control-icon className="size-3" />
        ) : null}
        {contextWindow ? (
          <span
            // A label, so icon-only footers drop it; compacted rows drop it before the model.
            data-composer-control-label
            data-composer-secondary-trait
            className="max-w-24 truncate text-xs"
          >
            {contextWindow}
          </span>
        ) : null}
      </span>
    ),
  };
}

const TONE = {
  fast: "[--tone:var(--color-amber-600)] dark:[--tone:var(--color-amber-400)]",
  ultracode: "[--tone:var(--color-violet-600)] dark:[--tone:var(--color-violet-400)]",
  option: "[--tone:var(--color-sky-600)] dark:[--tone:var(--color-sky-400)]",
  cyber: "[--tone:var(--color-emerald-600)] dark:[--tone:var(--color-emerald-400)]",
} as const;

const HEAT_STOPS: ReadonlyArray<readonly [number, readonly [number, number, number]]> = [
  [0, [96, 165, 250]],
  [0.35, [129, 140, 248]],
  [0.6, [192, 132, 252]],
  [0.82, [244, 114, 182]],
  [1, [251, 146, 60]],
];

function heatColor(progress: number) {
  const upper = HEAT_STOPS.findIndex(([at]) => at >= progress);
  const [toAt, to] = HEAT_STOPS[Math.max(upper, 1)]!;
  const [fromAt, from] = HEAT_STOPS[Math.max(upper, 1) - 1]!;
  const mix = (progress - fromAt) / (toAt - fromAt);
  return `rgb(${from.map((channel, index) => Math.round(channel + (to[index]! - channel) * mix)).join(" ")})`;
}

const SLIDER_UNITS_PER_LEVEL = 100;
const STOP_POSITION = "left-[calc(var(--edge)+(100%-var(--edge)*2)*var(--at))]";

interface EffortChoice {
  readonly id: string;
  readonly label: string;
  readonly description?: string | undefined;
  readonly isDefault?: boolean | undefined;
}

function EffortSlider(props: {
  label: string;
  choices: ReadonlyArray<EffortChoice>;
  value: string;
  offScaleLabel?: string | undefined;
  disabled?: boolean;
  onChange: (id: string) => void;
}) {
  const { choices } = props;
  const found = choices.findIndex((choice) => choice.id === props.value);
  const unset = found < 0;
  const index = unset
    ? Math.max(
        0,
        choices.findIndex((choice) => choice.isDefault),
      )
    : found;
  const max = Math.max(choices.length - 1, 1);
  const [dragPosition, setDragPosition] = useState<number | null>(null);
  const position = dragPosition ?? index * SLIDER_UNITS_PER_LEVEL;
  const shown = Math.round(position / SLIDER_UNITS_PER_LEVEL);
  const progress = position / (max * SLIDER_UNITS_PER_LEVEL);
  const pick = (next: number) => {
    const choice = choices[Math.min(Math.max(next, 0), choices.length - 1)];
    if (choice && choice.id !== props.value) props.onChange(choice.id);
  };
  return (
    <Slider.Root
      value={position}
      min={0}
      max={max * SLIDER_UNITS_PER_LEVEL}
      step={1}
      disabled={props.disabled ?? false}
      thumbAlignment="edge"
      onValueChange={(next, details) => {
        if (details.reason === "keyboard") {
          pick(
            next <= 0
              ? 0
              : next >= max * SLIDER_UNITS_PER_LEVEL
                ? choices.length - 1
                : index + Math.sign(next - index * SLIDER_UNITS_PER_LEVEL),
          );
          return;
        }
        if (details.reason === "drag") setDragPosition(next);
        pick(Math.round(next / SLIDER_UNITS_PER_LEVEL));
      }}
      onValueCommitted={() => setDragPosition(null)}
      className="group/effort [--edge:13px] data-disabled:opacity-64"
      style={
        {
          "--progress": progress,
          "--tone": heatColor(progress),
        } as CSSProperties
      }
    >
      <Slider.Control className="relative h-6.5 cursor-pointer touch-none rounded-xl bg-foreground/6 ring-1 ring-foreground/7 ring-inset has-focus-visible:ring-2 has-focus-visible:ring-foreground/25 inset-shadow-xs inset-shadow-black/35 select-none group-data-disabled/effort:cursor-not-allowed">
        <div
          className={cn(
            "absolute inset-y-0 left-0 w-[calc(var(--edge)*2+(100%-var(--edge)*2)*var(--progress))] rounded-xl bg-linear-to-r from-(--tone)/6 to-(--tone)/28 inset-shadow-2xs inset-shadow-white/8 transition-[width] duration-200 ease-out group-data-dragging/effort:transition-none",
            unset && "opacity-0",
          )}
        />
        {choices.map((choice, at) => (
          <span
            key={choice.id}
            aria-hidden="true"
            className={cn(
              "absolute top-1/2 -ms-0.5 -mt-0.5 size-1 rounded-full bg-foreground/28",
              STOP_POSITION,
              at === shown && !unset && "opacity-0",
            )}
            style={{ "--at": at / max } as CSSProperties}
          />
        ))}
        <Slider.Track className="mx-0.75 h-full">
          <Slider.Thumb
            getAriaLabel={() => props.label}
            getAriaValueText={(_, value) =>
              (unset
                ? props.offScaleLabel
                : choices[Math.round(value / SLIDER_UNITS_PER_LEVEL)]?.label) ?? ""
            }
            className={cn(
              "size-5 rounded-lg bg-linear-to-b from-white to-zinc-25 shadow-md ring-1 ring-black/25 transition-[inset-inline-start,scale] duration-200 ease-out group-data-dragging/effort:scale-106 group-data-dragging/effort:transition-[scale]",
              unset && "opacity-0",
            )}
          />
        </Slider.Track>
      </Slider.Control>
      <div className="relative mt-1.5 h-4">
        {choices.map((choice, at) => {
          const label = (
            <button
              type="button"
              tabIndex={-1}
              disabled={props.disabled}
              onClick={() => pick(at)}
              className={cn(
                "absolute top-0 cursor-pointer whitespace-nowrap text-2xs leading-4 text-muted-foreground transition-colors hover:text-foreground disabled:pointer-events-none",
                STOP_POSITION,
                at === 0
                  ? "-translate-x-[calc(var(--edge)-2px)]"
                  : at === choices.length - 1
                    ? "-translate-x-[calc(100%-var(--edge)+2px)]"
                    : "-translate-x-1/2",
                at === shown && !unset && "font-medium text-foreground",
              )}
              style={{ "--at": at / max } as CSSProperties}
            >
              {choice.label}
            </button>
          );
          return choice.description ? (
            <SharedTooltipTrigger
              key={choice.id}
              render={label}
              label={choice.description}
              className="max-w-56"
            />
          ) : (
            <span key={choice.id}>{label}</span>
          );
        })}
      </div>
    </Slider.Root>
  );
}

function NoEffortRow() {
  return (
    <div className="px-0.5 text-muted-foreground text-xs">
      <T>No effort levels</T>
    </div>
  );
}

function EffortControl(props: { traits: TraitsSelectionInput }) {
  const gt = useGT();
  const messages = useMessages();
  const traits = useTraitsSelection(props.traits);
  const { effort } = pickerControls(traits.selectDescriptors, traits.booleanDescriptors);
  if (traits.modelIsUnavailable) {
    return (
      <div className="flex flex-col gap-1 px-0.5 text-xs">
        {traits.descriptors.map((descriptor) => {
          const value = traits.currentLabel(descriptor);
          return value ? (
            <div key={descriptor.id} className="flex gap-2">
              <span className="text-muted-foreground">{descriptor.label}</span>
              <span className="text-muted-foreground/80">{value}</span>
            </div>
          ) : null;
        })}
      </div>
    );
  }
  if (!effort) return <NoEffortRow />;
  if (effort.kind === "boolean") {
    const { descriptor } = effort;
    return (
      <EffortSlider
        label={descriptor.label}
        choices={[
          { id: "off", label: gt({ context: "option state" })`Off` },
          { id: "on", label: gt({ context: "option state" })`On` },
        ]}
        value={descriptor.currentValue === true ? "on" : "off"}
        onChange={(id) => traits.changeBoolean(descriptor.id, id === "on")}
      />
    );
  }
  const { descriptor } = effort;
  const choices = selectableProviderOptionChoices(descriptor);
  if (choices.length < 2) {
    return choices[0] ? (
      <div className="px-0.5 text-muted-foreground text-xs">{choices[0].label}</div>
    ) : (
      <NoEffortRow />
    );
  }
  const value = traits.selectValue(descriptor);
  const locked =
    descriptor.id === traits.primarySelectDescriptor?.id && traits.ultrathinkInBodyText;
  return (
    <>
      {locked ? (
        <div className="mb-2 px-0.5 text-muted-foreground/80 text-xs">
          {messages(ULTRATHINK_IN_BODY_NOTE)}
        </div>
      ) : null}
      <EffortSlider
        label={descriptor.label}
        choices={choices}
        value={value}
        offScaleLabel={descriptor.options.find((option) => option.id === value)?.label}
        disabled={locked}
        onChange={(id) => traits.changeSelect(descriptor, id)}
      />
    </>
  );
}

/** The model picker's effort section: the selected model's reasoning levels on a slider. */
export function ComposerEffortSection(props: { traits: TraitsSelectionInput | null }) {
  const picker = use(DockedPickerContext);
  return (
    <>
      <div className="mb-2 flex items-center gap-1.5 px-0.5 text-muted-foreground text-sm">
        {picker.entry ? (
          <ProviderInstanceIcon
            driverKind={picker.entry.driverKind}
            displayName={picker.entry.displayName}
            accentColor={picker.entry.accentColor}
            acpRegistryAgentId={picker.entry.acpRegistryAgentId}
            acpRegistryIconUrl={picker.entry.acpRegistryIconUrl}
            className="size-3.5"
            iconClassName="size-3.5"
          />
        ) : null}
        <span className="min-w-0 truncate">{picker.modelLabel}</span>
      </div>
      {props.traits ? <EffortControl traits={props.traits} /> : <NoEffortRow />}
    </>
  );
}

const FOOTER_GROUP = "flex shrink-0 rounded-lg bg-input/40 p-0.5";
const FOOTER_SEGMENT =
  "flex h-6 cursor-pointer items-center justify-center gap-1 px-2 text-muted-foreground text-xs outline-none first:rounded-l-md last:rounded-r-md hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset data-popup-open:text-foreground data-checked:bg-(--tone)/13 data-checked:text-foreground [&_svg]:transition-transform [&_svg]:duration-200 hover:[&_svg]:-rotate-6 hover:[&_svg]:scale-115 data-checked:[&_svg]:text-(--tone) data-checked:[&_svg]:drop-shadow-xs data-checked:[&_svg]:drop-shadow-(--tone)/65";

function FooterToggle(props: {
  tone: keyof typeof TONE;
  pressed: boolean;
  description?: string | undefined;
  onToggle: () => void;
  children: ReactNode;
}) {
  const buttonProps = {
    type: "button",
    "aria-pressed": props.pressed,
    "data-checked": props.pressed || undefined,
    className: cn(FOOTER_SEGMENT, TONE[props.tone]),
    onClick: props.onToggle,
  } as const;
  if (!props.description) return <button {...buttonProps}>{props.children}</button>;
  return (
    <SharedTooltipTrigger render={<button {...buttonProps} />} label={props.description}>
      {props.children}
    </SharedTooltipTrigger>
  );
}

type TraitsSelection = ReturnType<typeof useTraitsSelection>;

const NEUTRAL_SPEED_IDS: ReadonlySet<string> = new Set(["default", "standard"]);

function SpeedControl(props: { traits: TraitsSelection }) {
  const gt = useGT();
  const { traits } = props;
  const { speedSelect, fastToggle } = splitSpeed(
    traits.selectDescriptors,
    traits.booleanDescriptors,
  );
  if (fastToggle) {
    const on = fastToggle.currentValue === true;
    return (
      <div className={FOOTER_GROUP}>
        <FooterToggle
          tone="fast"
          pressed={on}
          onToggle={() => traits.changeBoolean(fastToggle.id, !on)}
        >
          <FastBolt ultra={false} />
          {gt({ context: "response speed" })`Fast`}
        </FooterToggle>
      </div>
    );
  }
  if (!speedSelect) return null;
  const choices = selectableProviderOptionChoices(speedSelect);
  const standard = choices.find((choice) => NEUTRAL_SPEED_IDS.has(choice.id));
  const value = traits.selectValue(speedSelect);
  return (
    <div role="group" aria-label={speedSelect.label} className={FOOTER_GROUP}>
      {choices
        .filter((choice) => choice !== standard)
        .map((choice) => (
          <FooterToggle
            key={choice.id}
            tone="fast"
            pressed={choice.id === value}
            description={choice.description}
            onToggle={() =>
              traits.changeSelect(
                speedSelect,
                choice.id === value && standard ? standard.id : choice.id,
              )
            }
          >
            <FastBolt ultra={choice.label === "Ultrafast"} />
            {choice.label}
          </FooterToggle>
        ))}
    </div>
  );
}

const OPTION_ICONS: Partial<Record<string, LucideIcon>> = {
  thinking: BrainIcon,
  contextWindow: ScrollTextIcon,
  cyberAccessProgram: FingerprintIcon,
};

const SESSION_MODE_ICONS: Partial<Record<string, LucideIcon>> = {
  "accept-edits": CodeIcon,
  smart: BotIcon,
  ask: MessageCircleQuestionIcon,
  plan: ListChecksIcon,
  bypass: ShieldOffIcon,
};

/** One option besides reasoning and speed, such as an agent's session mode, as a footer menu. */
function OptionMenu(props: { descriptor: SelectDescriptor; traits: TraitsSelection }) {
  const gt = useGT();
  const { descriptor, traits } = props;
  const choices = selectableProviderOptionChoices(descriptor);
  const value = traits.selectValue(descriptor);
  const current = choices.find((choice) => choice.id === value);
  const isCyber = descriptor.id === "cyberAccessProgram";
  const Icon =
    (descriptor.id === "mode" ? SESSION_MODE_ICONS[value] : OPTION_ICONS[descriptor.id]) ??
    SlidersHorizontalIcon;
  const showsLabel = descriptor.id !== "mode" && descriptor.id !== "contextWindow";
  const cyberActive = isCyber && current !== undefined && current.id !== "standard";
  const showsValue = !isCyber || cyberActive;
  return (
    <Menu modal={false}>
      <div className={cn(FOOTER_GROUP, "min-w-0 shrink")}>
        <MenuTrigger
          render={
            <button
              type="button"
              aria-label={`${descriptor.label}: ${current?.label ?? ""}`}
              data-checked={cyberActive || undefined}
              className={cn(FOOTER_SEGMENT, isCyber ? TONE.cyber : TONE.option, "min-w-0 max-w-40")}
            />
          }
        >
          <Icon aria-hidden="true" className="size-3 shrink-0" />
          {showsLabel ? (
            <span className="shrink-0">
              {isCyber
                ? gt({ context: "short name of the cyber access program option" })`Cyber`
                : descriptor.label}
            </span>
          ) : null}
          {showsValue ? <span className="truncate text-foreground">{current?.label}</span> : null}
          <ChevronUpIcon aria-hidden="true" className="size-3 shrink-0 opacity-70" />
        </MenuTrigger>
      </div>
      <MenuPopup
        side="top"
        align="start"
        className="max-w-72"
        data-model-picker-option-menu
        {...composerFloatingLayerProps}
      >
        <MenuGroup>
          <MenuGroupLabel>{descriptor.label}</MenuGroupLabel>
          <MenuRadioGroup
            value={value}
            onValueChange={(next: string) => {
              if (next !== value) traits.changeSelect(descriptor, next);
            }}
          >
            {choices.map((choice) => (
              <MenuRadioItem key={choice.id} value={choice.id} closeOnClick>
                <span className="flex items-center gap-3">
                  <span className="flex min-w-0 flex-1 flex-col">
                    <span className="truncate">{choice.label}</span>
                    {choice.description ? (
                      <span className="line-clamp-2 text-muted-foreground text-xs">
                        {choice.description}
                      </span>
                    ) : null}
                  </span>
                  {choice.isDefault ? (
                    <span className="text-muted-foreground/70 text-xs">
                      {gt({ context: "marks the default option" })`Default`}
                    </span>
                  ) : null}
                  <MenuRadioItemIndicator />
                </span>
              </MenuRadioItem>
            ))}
          </MenuRadioGroup>
        </MenuGroup>
      </MenuPopup>
    </Menu>
  );
}

function FooterOptions(props: { traits: TraitsSelectionInput }) {
  const traits = useTraitsSelection(props.traits);
  if (traits.modelIsUnavailable) return null;
  const { ultracodeToggle } = splitSpeed(traits.selectDescriptors, traits.booleanDescriptors);
  const { others } = pickerControls(traits.selectDescriptors, traits.booleanDescriptors);
  return (
    <>
      <SpeedControl traits={traits} />
      {ultracodeToggle ? (
        <div className={FOOTER_GROUP}>
          <FooterToggle
            tone="ultracode"
            pressed={ultracodeToggle.currentValue === true}
            description={ultracodeToggle.description}
            onToggle={() =>
              traits.changeBoolean(ultracodeToggle.id, ultracodeToggle.currentValue !== true)
            }
          >
            <WorkflowIcon aria-hidden="true" className="size-3" />
            {ultracodeToggle.label}
          </FooterToggle>
        </div>
      ) : null}
      {others.map((control) => {
        if (control.kind === "select") {
          return (
            <OptionMenu
              key={control.descriptor.id}
              descriptor={control.descriptor}
              traits={traits}
            />
          );
        }
        const { descriptor } = control;
        const Icon = OPTION_ICONS[descriptor.id] ?? SlidersHorizontalIcon;
        return (
          <div key={descriptor.id} className={FOOTER_GROUP}>
            <FooterToggle
              tone="option"
              pressed={descriptor.currentValue === true}
              description={descriptor.description}
              onToggle={() => traits.changeBoolean(descriptor.id, descriptor.currentValue !== true)}
            >
              <Icon aria-hidden="true" className="size-3" />
              {descriptor.label}
            </FooterToggle>
          </div>
        );
      })}
    </>
  );
}

/** Permissions change rarely, so the footer names the mode and nests the choice in a menu. */
function PermissionsMenu(props: {
  runtimeMode: RuntimeMode;
  options: ReadonlyArray<RuntimeModeOption>;
  onChange: (mode: RuntimeMode) => void;
}) {
  const gt = useGT();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const [menuOpen, setMenuOpen] = useState(false);
  const current = props.options.find((option) => option.mode === props.runtimeMode);
  if (!current) return null;
  const CurrentIcon = current.icon;
  return (
    <Menu
      open={menuOpen}
      onOpenChange={setMenuOpen}
      onOpenChangeComplete={(open) => {
        if (open) focusCheckedPermission(triggerRef.current);
      }}
    >
      <MenuTrigger
        render={
          <button
            ref={triggerRef}
            type="button"
            data-composer-permissions-trigger
            aria-label={gt`Permissions: ${{ mode: current.label }}`}
            className={cn(
              "ms-auto flex h-7 shrink-0 cursor-pointer items-center gap-1.5 rounded-md px-2 text-muted-foreground text-xs outline-none hover:bg-foreground/[0.09] hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset data-popup-open:bg-foreground/[0.09] data-popup-open:text-foreground",
              current.toneClassName,
            )}
          />
        }
      >
        <CurrentIcon aria-hidden="true" className="size-3.5 text-(--tone) transition-colors" />
        {current.label}
        <ChevronUpIcon aria-hidden="true" className="size-3" />
      </MenuTrigger>
      <MenuPopup
        side="top"
        align="end"
        {...composerFloatingLayerProps}
        onBlur={(event) => {
          // Base UI skips focus-out dismissal when focus returns to the pre-open trigger.
          if (
            event.relatedTarget instanceof Node &&
            !event.currentTarget.contains(event.relatedTarget) &&
            !triggerRef.current?.contains(event.relatedTarget)
          ) {
            setMenuOpen(false);
          }
        }}
        onKeyDown={(event) => {
          const modified = event.shiftKey || event.altKey || event.ctrlKey || event.metaKey;
          if (event.key !== "Tab" || modified) return;
          // Tab past the last footer item hits the popover's guard and focuses its trigger.
          event.preventDefault();
          setMenuOpen(false);
          triggerRef.current?.focus();
        }}
      >
        <ComposerPermissionsSection
          runtimeMode={props.runtimeMode}
          runtimeModeOptions={props.options}
          onRuntimeModeChange={props.onChange}
          keepOpenOnPick
        />
      </MenuPopup>
    </Menu>
  );
}

/** The model picker's footer: speed and options stay one click away, permissions one menu deeper. */
export function ComposerPickerFooter(props: {
  traits: TraitsSelectionInput | null;
  runtimeMode: RuntimeMode;
  runtimeModeOptions: ReadonlyArray<RuntimeModeOption>;
  onRuntimeModeChange: (mode: RuntimeMode) => void;
}) {
  return (
    <div
      data-model-picker-footer
      className="flex items-center gap-1.5 border-t border-border/70 bg-muted/40 px-3 py-2"
    >
      {props.traits ? (
        <div className="flex min-w-0 flex-1 items-center gap-1.5 overflow-x-auto [-ms-overflow-style:none] [scrollbar-width:none] [&::-webkit-scrollbar]:hidden">
          <FooterOptions traits={props.traits} />
        </div>
      ) : null}
      <PermissionsMenu
        runtimeMode={props.runtimeMode}
        options={props.runtimeModeOptions}
        onChange={props.onRuntimeModeChange}
      />
    </div>
  );
}

/**
 * Lets the picker's rows show and set each model's reasoning level. The selected model changes
 * in place; another model's level is remembered and applies when that model is picked.
 */
export function ModelPickerEffortScope(props: {
  traits: TraitsSelectionInput;
  instanceEntries: ReadonlyArray<ProviderInstanceEntry>;
  children: ReactNode;
}) {
  const gt = useGT();
  const messages = useMessages();
  const traits = useTraitsSelection(props.traits);
  const remembered = useComposerDraftStore((store) => store.stickyOptionsByModelByProvider);
  const rememberModelOptions = useComposerDraftStore((store) => store.rememberModelOptions);
  const switchChoices = [
    { id: "off", label: gt({ context: "option state" })`Off` },
    { id: "on", label: gt({ context: "option state" })`On` },
  ];
  const levelsOf = (control: PickerControl, value: string): ModelEffortLevels | null => {
    const choices =
      control.kind === "boolean"
        ? switchChoices
        : selectableProviderOptionChoices(control.descriptor);
    return choices.length > 1 ? { label: control.descriptor.label, choices, value } : null;
  };
  const switchValue = (descriptor: BooleanDescriptor) =>
    descriptor.currentValue === true ? "on" : "off";
  const selectedEffort = pickerControls(traits.selectDescriptors, traits.booleanDescriptors).effort;
  const selectedLocked =
    traits.modelIsUnavailable ||
    (selectedEffort?.descriptor.id === traits.primarySelectDescriptor?.id &&
      traits.ultrathinkInBodyText);
  const isSelected = (instanceId: ProviderInstanceId, model: string) =>
    instanceId === props.traits.instanceId && model === props.traits.model;
  const reasoningOf = (instanceId: ProviderInstanceId, model: string) => {
    const entry = props.instanceEntries.find((candidate) => candidate.instanceId === instanceId);
    if (!entry) return null;
    const models = entry.snapshot.models;
    const visibility = getTraitsSectionVisibility({
      provider: entry.driverKind,
      models,
      model,
      modelOptions: withImplicitFastModeDefault(
        getProviderModelCapabilities(models, model, entry.driverKind),
        remembered[instanceId]?.[model],
      ),
      resolve: messages,
    });
    if (visibility.modelIsUnavailable) return null;
    const effort = pickerControls(
      visibility.selectDescriptors,
      visibility.booleanDescriptors,
    ).effort;
    return effort ? { descriptors: visibility.descriptors, effort } : null;
  };
  return (
    <ModelPickerEffortContext
      value={{
        levelsFor: (instanceId, model) => {
          if (isSelected(instanceId, model)) {
            if (!selectedEffort || selectedLocked) return null;
            return levelsOf(
              selectedEffort,
              selectedEffort.kind === "boolean"
                ? switchValue(selectedEffort.descriptor)
                : traits.selectValue(selectedEffort.descriptor),
            );
          }
          const reasoning = reasoningOf(instanceId, model);
          if (!reasoning) return null;
          const { effort } = reasoning;
          return levelsOf(
            effort,
            effort.kind === "boolean"
              ? switchValue(effort.descriptor)
              : (getDescriptorStringValue(effort.descriptor) ?? ""),
          );
        },
        set: (instanceId, model, level) => {
          if (isSelected(instanceId, model)) {
            if (!selectedEffort || selectedLocked) return;
            if (selectedEffort.kind === "boolean") {
              traits.changeBoolean(selectedEffort.descriptor.id, level === "on");
            } else {
              traits.changeSelect(selectedEffort.descriptor, level);
            }
            return;
          }
          const reasoning = reasoningOf(instanceId, model);
          if (!reasoning) return;
          const { effort } = reasoning;
          rememberModelOptions(
            instanceId,
            model,
            buildProviderOptionSelectionsFromDescriptors(
              replaceDescriptorCurrentValue(
                reasoning.descriptors,
                effort.descriptor.id,
                effort.kind === "boolean" ? level === "on" : level,
              ),
            ) ?? [],
          );
        },
      }}
    >
      {props.children}
    </ModelPickerEffortContext>
  );
}
