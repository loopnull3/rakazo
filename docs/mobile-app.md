# Mobile app

Chat with your bots, answer their questions, watch their computers and take calls from your phone.

## Install

- iPhone, iPhone Duo and iPad: [App Store](https://apps.apple.com/app/rakazo/id6801531099).
- Android: [Google Play](https://play.google.com/store/apps/details?id=com.rakazo.app).

You can also choose **Get the mobile app** from the account menu in the web or desktop app.

## Sign in

Sign in with your rakazo.com account. To use your own server instead, tap **Use a custom server** on
the sign-in screen and enter its address. For a server on your local network, follow
[Connecting a phone on the same network](./self-host-clients.md#connecting-a-phone-on-the-same-network);
over Tailscale, follow [Connecting a phone over Tailscale](./self-host-clients.md#connecting-a-phone-over-tailscale).
The desktop app's **This computer** server can't be reached from a phone; see
[Desktop "This computer" servers](./self-host-clients.md#desktop-this-computer-servers).

Custom servers you switch to or away from are listed on that screen, so you can switch back with
one tap (the five most recent are kept, counting the one in use; press and hold one to remove it). The app is signed in to one server at a
time: to use another, sign out, open the server screen from the sign-in screen and pick it, then
sign in there. Changing the server signs the device out of the previous one, as described in
[Apps and clients](./self-host-clients.md#connect-mobile-clients).

## What you can do

- Chat with bots and groups, attach photos, files or camera shots, and talk instead of typing.
- Answer questions and [approvals](./approvals.md), and save credentials a bot asks for.
- Open a bot's profile to see its **Computer** and settings, or go to **Routines** to
  [create or edit a routine](./routines.md#on-mobile).
- Take control of a bot's computer, with an on-screen keyboard.
- Call a bot, or answer when a bot calls you. See [Voice and calls](./voice-and-calls.md).
- Connect apps, manage skills, models, voice, approvals, chat apps and your vault from Settings.

The first time you send something, the app asks permission to share it with the AI services your
server uses. Review or withdraw it later in **AI data sharing** in Settings.

On an iPad, an unfolded iPhone Duo or an Android tablet, the chat list stays beside the open chat.

Turn off **Haptics** in Settings if you don't want touch feedback.

## What stays on web and desktop

- [Teach a task](./skills.md#teach-a-task-by-showing-it).
- [Using your own computer](./desktop-app.md) with bots.

## Notifications

Bots notify you when they finish or need input, controlled per bot with
**When it finishes or needs input** in its settings.

On iOS, Live Activities show bots at work on the Lock Screen and in the Dynamic Island.
They are unavailable with the App Store build connected to a self-hosted server; see
[the APNs requirements](./self-host-clients.md#mobile-incoming-calls).

On Android, **Notifications** in Settings also lets you choose which kinds you get, including a live
working status while a bot runs.

## Cover screen

On a Galaxy Z Flip with a Flex Window, add the **Rakazo** widget in **Settings → Cover screen →
Widgets**. It shows the latest reply from the bot you talked to last.

- Tap the microphone and speak. The phone turns your words into text and sends them to the bot.
  Its reply appears on the cover screen as the bot writes it, and the phone's text-to-speech voice
  reads it aloud a sentence at a time; tapping the microphone again stops it. The first time, the
  phone may download its offline speech pack for your language.
- Tap the bot's name to switch to another bot.
- When the bot asks for an [approval](./approvals.md), **Allow** and **Deny** appear. Allow asks
  you to unlock the phone first. Requests that need more, such as payments, credentials or choices
  with more options, ask you to open the phone.

The cover screen uses the account and server the app is signed in to. Before the first message to
a bot, agree to AI data sharing once in the app.

### Speech on the Snapdragon NPU

An Android build can recognize speech on the phone's Hexagon NPU instead, with
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) and SenseVoice Small (Korean, English,
Japanese, Chinese and Cantonese). It works on Snapdragon 888 through 8 Elite Gen 5 (SM8350 to
SM8850); the Galaxy Z Flip5 is SM8550 with Hexagon v73. Build the engine once with the Android NDK,
then build the app as usual:

```sh
ANDROID_NDK=$HOME/Android/Sdk/ndk/27.2.12479018 HTP_ARCHS=v73 \
  apps/mobile/modules/rakazo-notifications/android/npu-speech/build.sh
```

With `HTP_ARCHS=v73` the engine adds about 35 MB to the app; leaving it out supports every phone
above for about 50 MB more. The build adds Qualcomm's QNN runtime, which sherpa-onnx redistributes
from the Qualcomm AI Runtime SDK under Qualcomm's license. Delete `npu-speech/build` to go back to
the phone's recognizer.

The first time the cover assistant opens on Wi-Fi, the phone downloads the model compiled for its
chip (about 160 MB, unpacked to about 250 MB), with progress in a notification. Until then, and on
other phones, the phone's own recognizer listens. One utterance can last up to 10 seconds; voice
detection ends it after a short pause. If the NPU refuses the model, the app falls back to the
phone's recognizer until it is updated or reinstalled.

## Wake word

On Android, an app built with the speech engine above can listen for a word you choose and pass
what you say after it to the bot whose chat you opened last. Turn on **Listen for the wake word**
in **Settings → General → Wake word**, then type the word.

- Say the word, then your request in the same breath: "Rakazo, text Mom that I'll be late". Or say
  the word alone, wait for the tone, and say the request.
- The reply is read aloud as the bot writes it. Saying the word again stops it and starts a new
  request. When the bot asks a question, answer within a few seconds without the word.
- Approvals and cards that need the full app ask you to open the phone.

Speech is recognized on the phone; only the request after the word reaches your server. Snapdragon
phones that run the NPU model use it. Other phones, such as Exynos Galaxy phones, download the
SenseVoice model for the CPU (about 160 MB) on Wi-Fi the first time. A notification shows while the
phone listens, with **Turn off**. Listening pauses while the cover assistant or a call uses the
microphone, and starts again whenever the app comes to the front.

## Shortcuts and Siri

On iPhone, Rakazo adds actions to Shortcuts, Siri and the Action button:

- **Message Bot** and **Ask Bot**: send a message. Ask Bot also returns the reply.
- **Record Message**: talk, then pause or press again to send it to the bot whose chat you opened last.
  Progress shows in the Dynamic Island and on the Lock Screen.
- **Open Bot**, **Start Voice Chat** and **Run Routine**.

## Share to a bot

On iOS, open another app's share sheet and choose **Rakazo** to share text, a link, images or files.
Pick a bot to open the chat with the shared content in the draft, then review it before sending.

On Android, share text, images, audio, video, PDFs or files from another app to Rakazo.
Pick a bot to open the chat with the shared content in the draft, then review it before sending.
