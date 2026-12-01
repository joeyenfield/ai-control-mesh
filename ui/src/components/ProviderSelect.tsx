import { useState } from "react";
import type { Backend, BackendModels } from "../api";
import { useModels, useStatus } from "../hooks";
import { isHosted, providerLabel } from "../routes";

/** What people call a backend: the label someone gave it, else its name (which stays its id). */
export const backendTitle = (name: string, backend?: Pick<Backend, "label"> | null) => backend?.label || name;

interface Choice {
  name: string;
  text: string;
}

interface Group {
  key: string;
  label: string;
  choices: Choice[];
}

type StatusBackend = Partial<Backend> & { shared?: boolean };

/** What kind of model server it is, in words: an OpenAI-compatible server on a machine is a server, not a hosted API. */
const kindOf = (backend: StatusBackend | undefined) =>
  backend?.type === "api" && backend.machine ? "OpenAI-compatible server" : providerLabel(backend?.type);

export function hostOf(url: string) {
  try {
    return new URL(url).host;
  } catch {
    return url;
  }
}

/**
 * The providers an agent can use, grouped by where they run: the machine it starts on first, then
 * your other machines, hosted APIs and providers shared with your organization. Each one shows the
 * name people gave it and what it is, and says when it's offline or the one used by default.
 */
export function providerGroups(
  names: string[],
  backends: Record<string, StatusBackend> | undefined,
  listings: Record<string, BackendModels> | undefined,
  { here, preferred }: { here?: string; preferred?: string } = {},
): Group[] {
  const groups = new Map<string, Group>();
  const add = (key: string, label: string, choice: Choice) => {
    if (!groups.has(key)) groups.set(key, { key, label, choices: [] });
    groups.get(key)!.choices.push(choice);
  };
  for (const name of names) {
    const backend = backends?.[name];
    const listing = listings?.[name];
    const suffix = `${name === preferred ? " (default)" : ""}${listing && !listing.online ? " — offline" : ""}`;
    if (backend?.shared) {
      add("shared", "Shared with your organization", { name, text: `${backendTitle(name, backend)} · ${kindOf(backend)}${suffix}` });
    } else if (backend?.machine && backend.machine_name) {
      // Without a label, the kind leads and the name follows: it's what --backend takes.
      const text = backend.label ? `${backend.label} · ${kindOf(backend)}` : `${kindOf(backend)} · ${name}`;
      const mine = backend.machine === here;
      add(mine ? " here" : `machine:${backend.machine_name}`, mine ? `On ${backend.machine_name}, where it starts` : `On ${backend.machine_name}`, { name, text: text + suffix });
    } else if (isHosted(backend as Backend | undefined)) {
      add("~hosted", "Hosted APIs", { name, text: `${backendTitle(name, backend)} · ${(backend?.url && hostOf(backend.url)) || kindOf(backend)}${suffix}` });
    } else {
      add("~other", "Other providers", { name, text: `${backendTitle(name, backend)} · ${kindOf(backend)}${suffix}` });
    }
  }
  // The machine it starts on first, then the other machines by name, then hosted, shared and the rest.
  const rank = (key: string) => (key === " here" ? 0 : key.startsWith("machine:") ? 1 : key === "~hosted" ? 2 : key === "shared" ? 3 : 4);
  return [...groups.values()].sort((a, b) => rank(a.key) - rank(b.key) || a.label.localeCompare(b.label));
}

/** One line under the list on the chosen provider: where it runs, whether it answers, and its name for --backend. */
function describe(name: string, backend: StatusBackend | undefined, listing: BackendModels | undefined) {
  const where = backend?.machine_name
    ? `${kindOf(backend)} on ${backend.machine_name}`
    : backend?.url
      ? `${kindOf(backend)} at ${hostOf(backend.url)}`
      : kindOf(backend);
  return (
    <>
      {where}
      {listing && !listing.online && <span className="bad"> · offline{listing.error ? `: ${listing.error}` : ""}</span>}
      {" · "}its name is <code>{name}</code>
    </>
  );
}

/**
 * The providers to leave out of the list until asked for: those whose model server doesn't answer. The
 * one chosen and the agent's default stay, and so does everything when nothing else would be left.
 */
export function offlineProviders(names: string[], listings: Record<string, BackendModels> | undefined, keep: string[]) {
  const offline = names.filter((name) => listings?.[name] && !listings[name].online && !keep.includes(name));
  return offline.length < names.filter((name) => !keep.includes(name)).length ? offline : [];
}

/**
 * Choosing an agent's provider. defaultLabel adds a first choice, "", that lets the server pick
 * (the agent's default, preferred); without it, preferred is just marked in the list. Offline
 * providers are hidden until "Show offline" is chosen.
 */
export function ProviderSelect({ label, names, value, onChange, preferred, here, defaultLabel }: {
  label: string;
  names: string[];
  value: string;
  onChange: (name: string) => void;
  preferred?: string;
  here?: string;
  defaultLabel?: string;
}) {
  const status = useStatus();
  const models = useModels();
  const backends = status.data?.backends as Record<string, StatusBackend> | undefined;
  const [showOffline, setShowOffline] = useState(false);
  const hidden = offlineProviders(names, models.data?.backends, [value, preferred ?? ""]);
  const listed = showOffline ? names : names.filter((name) => !hidden.includes(name));
  const groups = providerGroups(listed, backends, models.data?.backends, { here, preferred });
  const shown = value || (defaultLabel ? preferred ?? "" : "");
  return (
    <label className="field">
      {label}
      <select value={value} onChange={(event) => onChange(event.target.value)}>
        {defaultLabel !== undefined && (
          <option value="">
            {defaultLabel}
            {preferred ? `: ${groups.flatMap((group) => group.choices).find((choice) => choice.name === preferred)?.text.replace(" (default)", "") ?? backendTitle(preferred, backends?.[preferred])}` : ""}
          </option>
        )}
        {groups.map((group) => (
          <optgroup key={group.key} label={group.label}>
            {group.choices.map((choice) => (
              <option key={choice.name} value={choice.name}>
                {choice.text}
              </option>
            ))}
          </optgroup>
        ))}
      </select>
      {(shown || hidden.length > 0) && (
        <small>
          {shown && describe(shown, backends?.[shown], models.data?.backends[shown])}
          {hidden.length > 0 && (
            <>
              {shown && <br />}
              <button type="button" className="link-button" onClick={() => setShowOffline(!showOffline)}>
                {showOffline ? "Hide offline" : `Show ${hidden.length} offline`}
              </button>
            </>
          )}
        </small>
      )}
    </label>
  );
}
