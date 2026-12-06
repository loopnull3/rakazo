import { useLingui } from "@lingui/react/macro";
import { bestEffort } from "@rakazo/logging/best-effort";
import { useEffect, useRef, useState } from "react";
import { Text } from "react-native";
import { errorText } from "../../lib/api/user-error";
import { useThemedStyles } from "../../lib/native/native";
import type { WakeWordSettings } from "../../lib/notifications/live-notifications";
import { getWakeWord, setWakeWord } from "../../lib/notifications/live-notifications";
import { createQueuedSave } from "../../lib/query/queued-save";
import { createSettingsPageStyles } from "../../lib/settings/settings-page-styles";
import { microphonePermission } from "../../lib/voice/voice-clip";
import { SettingsGroup, SettingsInputRow, SettingsSwitch } from "./settings-group";

/** Android: talk to the bot opened last, hands-free, after a word the phone listens for. */
export function WakeWordSettingsGroup() {
  const { t } = useLingui();
  const styles = useThemedStyles(createSettingsPageStyles);
  const [settings, setSettings] = useState<WakeWordSettings | null>(null);
  const [word, setWord] = useState("");
  const [error, setError] = useState<string | null>(null);
  const queue = useRef<ReturnType<typeof createQueuedSave<WakeWordSettings>> | null>(null);

  useEffect(() => {
    void bestEffort("read the wake word setting", getWakeWord()).then((read) => {
      setSettings(read ?? null);
      setWord(read?.word ?? "");
    });
  }, []);

  if (!settings) return null;
  const current = settings;

  const update = (next: WakeWordSettings) => {
    queue.current ??= createQueuedSave(current, {
      onChange: setSettings,
      equals: (a, b) => a.on === b.on && a.word === b.word,
      save: setWakeWord,
      onError: (cause) => setError(errorText(cause, t`Could not save`)),
    });
    setError(null);
    queue.current.update(next);
  };

  const turnOn = async () => {
    if (!(await microphonePermission(new AbortController().signal)).granted) {
      setError(t`Allow microphone access to use a wake word.`);
      return;
    }
    const chosen = word.trim() || t`Rakazo`;
    setWord(chosen);
    update({ on: true, word: chosen });
  };

  return (
    <SettingsGroup accessibilityLabel={t`Wake word`} label={t`Wake word`}>
      <SettingsSwitch
        label={t`Listen for the wake word`}
        detail={t`Say it, then your request, to ask the bot you opened last. Speech is recognized on this phone.`}
        value={current.on}
        onChange={(on) => (on ? void turnOn() : update({ ...current, on: false }))}
      />
      {current.on ? (
        <SettingsInputRow
          accessibilityLabel={t`Wake word`}
          autoCapitalize="none"
          autoCorrect={false}
          onChangeText={setWord}
          onEndEditing={() => {
            const chosen = word.trim();
            if (chosen) update({ on: true, word: chosen });
            else setWord(current.word);
          }}
          placeholder={t`Wake word`}
          returnKeyType="done"
          value={word}
        />
      ) : null}
      {error ? <Text style={styles.error}>{error}</Text> : null}
    </SettingsGroup>
  );
}
