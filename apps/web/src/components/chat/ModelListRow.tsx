import { type ProviderDriverKind, type ProviderInstanceId } from "@t3tools/contracts";
import { T, useGT } from "gt-react";
import { memo, useState } from "react";
import { CheckIcon, StarIcon } from "lucide-react";
import { getDisplayModelName } from "./providerIconUtils";
import { ComboboxItem } from "../ui/combobox";
import { Button } from "../ui/button";
import { Badge } from "../ui/badge";
import { Kbd } from "../ui/kbd";
import { cn } from "~/lib/utils";
import { modelPickerModelKey } from "./modelPickerKeys";
import { ProviderInstanceIcon } from "./ProviderInstanceIcon";
import { SharedTooltipTrigger } from "../ui/shared-tooltip";
import type { ModelEffortLevels } from "./ModelPickerContent";

function ModelEffortBars(props: { levels: ModelEffortLevels; onPick: (level: string) => void }) {
  const { choices } = props.levels;
  const [previewIndex, setPreviewIndex] = useState<number | null>(null);
  const index = choices.findIndex((choice) => choice.id === props.levels.value);
  const shownIndex = previewIndex ?? index;
  return (
    <span
      className="hidden items-center gap-1.5 transition-[display,opacity] transition-discrete duration-150 group-hover:inline-flex group-data-highlighted:inline-flex starting:opacity-0"
      onPointerLeave={() => setPreviewIndex(null)}
    >
      <span
        className={cn(
          "grid justify-items-end whitespace-nowrap text-2xs leading-4",
          previewIndex === null ? "text-muted-foreground" : "text-foreground",
        )}
      >
        {choices.map((choice, at) => (
          <span
            key={choice.id}
            aria-hidden={at !== shownIndex || undefined}
            className={cn(
              "col-start-1 row-start-1 transition-opacity duration-150",
              at !== shownIndex && "opacity-0",
            )}
          >
            {choice.label}
          </span>
        ))}
      </span>
      <span aria-hidden="true" className="flex h-5 items-end">
        {choices.map((choice, at) => (
          <button
            key={choice.id}
            type="button"
            tabIndex={-1}
            data-level={choice.id}
            onPointerEnter={() => setPreviewIndex(at)}
            onClick={(event) => {
              event.stopPropagation();
              props.onPick(choice.id);
            }}
            className="flex h-5 w-1.75 cursor-pointer items-end justify-center pb-0.75"
          >
            <span
              className={cn(
                "w-0.75 rounded-xs transition-colors",
                at > shownIndex
                  ? "bg-foreground/16"
                  : previewIndex === null
                    ? "bg-foreground/72"
                    : "bg-foreground",
              )}
              style={{ height: 5 + (9 * at) / Math.max(choices.length - 1, 1) }}
            />
          </button>
        ))}
      </span>
    </span>
  );
}

export const ModelListRow = memo(function ModelListRow(props: {
  index: number;
  slug: string;
  name: string;
  subProvider?: string | undefined;
  instanceId: ProviderInstanceId;
  driverKind: ProviderDriverKind;
  providerDisplayName: string;
  providerAccentColor?: string | undefined;
  acpRegistryAgentId?: string | undefined;
  acpRegistryIconUrl?: string | undefined;
  isFavorite: boolean;
  /** In Favorites every row is starred, so the star shows only on hover. */
  favoriteStarOnHover?: boolean;
  isSelected: boolean;
  /** Marks this instance apart from another of the same provider. */
  showInstanceBadge: boolean;
  showNewBadge?: boolean;
  unavailable?: boolean;
  jumpLabel?: string | null;
  disabledReason?: string | null;
  onToggleFavorite: (instanceId: ProviderInstanceId, slug: string) => void;
  /** Replaces the jump shortcut on hover with bars that pick this model at a level. */
  effortLevels?: ModelEffortLevels | null;
  onPickEffort?: (instanceId: ProviderInstanceId, slug: string, level: string) => void;
}) {
  const gt = useGT();
  const model = {
    slug: props.slug,
    name: props.name,
    subProvider: props.subProvider,
  };

  const row = (
    <ComboboxItem
      hideIndicator
      selectedFill={false}
      index={props.index}
      value={modelPickerModelKey(props.instanceId, props.slug)}
      disabled={Boolean(props.disabledReason)}
      className={cn(
        "group relative w-full !min-w-0 max-w-full cursor-pointer",
        props.disabledReason &&
          "data-disabled:pointer-events-auto data-disabled:cursor-not-allowed",
      )}
    >
      {/* One row shape in every tab: the logo names the provider, so Favorites needs no second line. */}
      <ProviderInstanceIcon
        driverKind={props.driverKind}
        displayName={props.providerDisplayName}
        accentColor={props.providerAccentColor}
        acpRegistryAgentId={props.acpRegistryAgentId}
        acpRegistryIconUrl={props.acpRegistryIconUrl}
        showBadge={props.showInstanceBadge}
        className="size-4"
        iconClassName="size-4"
        indicatorBackground="var(--popover)"
        badgeClassName="right-[-0.125rem] bottom-[-0.125rem] h-3 min-w-3 px-0.5 text-5xs"
      />
      <div className="flex min-w-0 flex-1 items-center gap-2 text-left">
        <div
          className="min-w-0 truncate text-sm font-normal leading-snug"
          // Names the row in full on hover only when it is cut off.
          onPointerEnter={(event) => {
            const name = event.currentTarget;
            name.title = name.scrollWidth > name.clientWidth ? getDisplayModelName(model) : "";
          }}
        >
          {getDisplayModelName(model)}
          {/* The logo is decorative, so name the provider for screen readers. */}
          <span className="sr-only">, {props.providerDisplayName}</span>
        </div>
        {props.isSelected ? <CheckIcon className="size-3.5 shrink-0" aria-hidden="true" /> : null}
        {props.subProvider ? (
          <span className="min-w-0 shrink truncate text-xs text-muted-foreground/70">
            {props.subProvider}
          </span>
        ) : null}
        {props.showNewBadge ? (
          <span
            className="shrink-0 rounded border border-update/35 bg-update/15 px-0.5 py-px text-3xs font-bold uppercase leading-none tracking-wide text-update-foreground"
            aria-label={gt`New model`}
          >
            {gt({ context: "badge on a newly added model" })`New`}
          </span>
        ) : null}
        {props.unavailable ? (
          <Badge variant="outline" size="sm">
            <T context="badge on a model that cannot be selected">Unavailable</T>
          </Badge>
        ) : null}
      </div>

      <div className="flex shrink-0 items-center gap-1.5">
        {props.effortLevels && props.onPickEffort ? (
          <ModelEffortBars
            levels={props.effortLevels}
            onPick={(level) => props.onPickEffort?.(props.instanceId, props.slug, level)}
          />
        ) : null}
        {props.jumpLabel ? (
          <span
            className={cn(
              "contents",
              props.effortLevels && "group-hover:hidden group-data-highlighted:hidden",
            )}
          >
            <Kbd>{props.jumpLabel}</Kbd>
          </span>
        ) : null}
        <SharedTooltipTrigger
          render={
            <Button
              size="icon-xs"
              variant="ghost-muted"
              onClick={(event) => {
                event.stopPropagation();
                props.onToggleFavorite(props.instanceId, props.slug);
              }}
              onKeyDown={(event) => {
                if (event.key !== "Escape") event.stopPropagation();
              }}
              disabled={Boolean(props.disabledReason)}
              aria-label={props.isFavorite ? gt`Remove from favorites` : gt`Add to favorites`}
            >
              <StarIcon
                className={cn(
                  "size-3.5 sm:size-3",
                  props.isFavorite && "fill-current text-warning",
                  (!props.isFavorite || props.favoriteStarOnHover) &&
                    "opacity-0 group-hover:opacity-100 group-data-highlighted:opacity-100 in-focus-visible:opacity-100 pointer-coarse:opacity-100",
                )}
              />
            </Button>
          }
          label={props.isFavorite ? gt`Remove from favorites` : gt`Add to favorites`}
          align="center"
        />
      </div>
    </ComboboxItem>
  );

  if (!props.disabledReason) {
    return row;
  }

  return (
    <SharedTooltipTrigger
      render={row}
      label={props.disabledReason}
      side="left"
      align="center"
      disabled={false}
    />
  );
});
