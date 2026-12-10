import { Slider } from "@base-ui/react/slider";
import type { LucideIcon } from "lucide-react";
import { type CSSProperties, type ReactNode, useState } from "react";

import { cn } from "~/lib/utils";
import { SharedTooltipTrigger } from "../ui/shared-tooltip";

const UNITS_PER_STEP = 100;
const EDGE_PX = 13;
const STOP_POSITION = "left-[calc(var(--edge)+(100%-var(--edge)*2)*var(--at))]";

export interface StepChoice {
  readonly id: string;
  readonly label: string;
  /** Shown as a tooltip on the choice's label under the track. */
  readonly description?: string | undefined;
  readonly isDefault?: boolean | undefined;
  /** Drawn at the choice's stop on the track, and on the thumb while it is the shown choice. */
  readonly icon?: LucideIcon | undefined;
  /** Sets `--tone` for the fill and thumb icon while this choice is shown. */
  readonly toneClassName?: string | undefined;
  readonly disabled?: boolean | undefined;
}

/**
 * Discrete choices on a track: drag, click anywhere, or use arrow keys; the thumb glides between
 * stops. `toneAt` colors the fill by position; otherwise the shown choice's `toneClassName` does.
 * `children` renders below the track with the choice the pointer hovers, or the shown one.
 */
export function StepSlider(props: {
  label: string;
  choices: ReadonlyArray<StepChoice>;
  value: string;
  offScaleLabel?: string | undefined;
  disabled?: boolean;
  showLabels?: boolean;
  toneAt?: (progress: number) => string;
  valueText?: (choice: StepChoice) => string;
  onChange: (id: string) => void;
  children?: (choice: StepChoice, previewing: boolean) => ReactNode;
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
  const [hoverIndex, setHoverIndex] = useState<number | null>(null);
  const position = dragPosition ?? index * UNITS_PER_STEP;
  const shown = Math.round(position / UNITS_PER_STEP);
  const progress = position / (max * UNITS_PER_STEP);
  const shownChoice = choices[shown];
  const ThumbIcon = unset ? undefined : shownChoice?.icon;
  const previewIndex = dragPosition === null ? (hoverIndex ?? shown) : shown;
  const pick = (next: number) => {
    const choice = choices[Math.min(Math.max(next, 0), choices.length - 1)];
    if (choice && !choice.disabled && choice.id !== props.value) props.onChange(choice.id);
  };
  const step = (direction: number) => {
    for (let at = index + direction; at >= 0 && at < choices.length; at += direction) {
      if (!choices[at]?.disabled) return pick(at);
    }
  };
  return (
    <Slider.Root
      value={position}
      min={0}
      max={max * UNITS_PER_STEP}
      step={1}
      disabled={props.disabled ?? false}
      thumbAlignment="edge"
      onValueChange={(next, details) => {
        if (details.reason === "keyboard") {
          if (next <= 0) pick(choices.findIndex((choice) => !choice.disabled));
          else if (next >= max * UNITS_PER_STEP)
            pick(choices.findLastIndex((choice) => !choice.disabled));
          else step(Math.sign(next - index * UNITS_PER_STEP));
          return;
        }
        if (details.reason === "drag") setDragPosition(next);
        pick(Math.round(next / UNITS_PER_STEP));
      }}
      onValueCommitted={() => setDragPosition(null)}
      className={cn(
        "group/step [--edge:13px] data-disabled:opacity-64",
        !props.toneAt && shownChoice?.toneClassName,
      )}
      style={
        {
          "--progress": progress,
          ...(props.toneAt ? { "--tone": props.toneAt(progress) } : {}),
        } as CSSProperties
      }
    >
      <Slider.Control
        onPointerMove={(event) => {
          const box = event.currentTarget.getBoundingClientRect();
          const ratio = (event.clientX - box.left - EDGE_PX) / (box.width - EDGE_PX * 2);
          setHoverIndex(Math.min(Math.max(Math.round(ratio * max), 0), choices.length - 1));
        }}
        onPointerLeave={() => setHoverIndex(null)}
        className="relative h-6.5 cursor-pointer touch-none rounded-xl bg-foreground/6 ring-1 ring-foreground/7 ring-inset has-focus-visible:ring-2 has-focus-visible:ring-foreground/25 inset-shadow-xs inset-shadow-black/35 select-none group-data-disabled/step:cursor-not-allowed"
      >
        <div
          className={cn(
            "absolute inset-y-0 left-0 w-[calc(var(--edge)*2+(100%-var(--edge)*2)*var(--progress))] rounded-xl bg-linear-to-r from-(--tone)/6 to-(--tone)/28 inset-shadow-2xs inset-shadow-white/8 transition-[width] duration-200 ease-out group-data-dragging/step:transition-none",
            unset && "opacity-0",
          )}
        />
        {choices.map((choice, at) => {
          const StopIcon = choice.icon;
          return StopIcon ? (
            <StopIcon
              key={choice.id}
              aria-hidden="true"
              className={cn(
                "absolute top-1/2 size-3 -translate-x-1/2 -translate-y-1/2 text-muted-foreground transition-opacity",
                STOP_POSITION,
                choice.disabled && "opacity-40",
                at === shown && !unset && "opacity-0",
              )}
              style={{ "--at": at / max } as CSSProperties}
            />
          ) : (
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
          );
        })}
        <Slider.Track className="mx-0.75 h-full">
          <Slider.Thumb
            getAriaLabel={() => props.label}
            getAriaValueText={(_, value) => {
              const choice = choices[Math.round(value / UNITS_PER_STEP)];
              if (unset || !choice) return props.offScaleLabel ?? "";
              return props.valueText ? props.valueText(choice) : choice.label;
            }}
            className={cn(
              "flex size-5 items-center justify-center rounded-lg bg-linear-to-b from-white to-zinc-25 shadow-md ring-1 ring-black/25 transition-[inset-inline-start,scale] duration-200 ease-out group-data-dragging/step:scale-106 group-data-dragging/step:transition-[scale]",
              unset && "opacity-0",
            )}
          >
            {ThumbIcon ? (
              <ThumbIcon aria-hidden="true" className="size-3 text-(--tone) brightness-75" />
            ) : null}
          </Slider.Thumb>
        </Slider.Track>
      </Slider.Control>
      {props.showLabels === false ? null : (
        <div className="relative mt-1.5 h-4">
          {choices.map((choice, at) => {
            const label = (
              <button
                type="button"
                tabIndex={-1}
                disabled={props.disabled || choice.disabled}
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
      )}
      {props.children && choices[previewIndex]
        ? props.children(choices[previewIndex], previewIndex !== index)
        : null}
    </Slider.Root>
  );
}
