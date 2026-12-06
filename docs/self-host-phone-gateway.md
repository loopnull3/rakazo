# Phone gateway: texts and calls from your own phone

The phone gateway lets bots send texts, look up contacts and place calls from a phone you own,
with its SIM and number. A small program on a Linux computer pairs with the phone over Bluetooth,
the way a car kit does, and offers the phone to Rakazo as an MCP server. Nothing needs to be
installed on the phone, and the phone doesn't need root.

During a call, an AI voice talks for you:

- It opens by saying it is your AI assistant calling for you, then works toward the goal the bot
  gave it.
- It speaks each sentence as soon as the model writes it, and stops talking as soon as the other
  person speaks over it.
- It hangs up when the goal is done, when the other person hangs up, or after 12 minutes. The bot
  then gets the transcript.

Speech recognition (SenseVoice) and the voice (Supertonic) run offline on the gateway computer. The
conversation itself uses a model server you choose, such as your own llama-server.

Calls are narrowband phone audio. The program follows the Bluetooth hands-free standard, but
phones and Bluetooth adapters differ, so try a test call to your own second phone first.

## What you need

- A Linux computer near the phone, with Bluetooth: a PC, or a Raspberry Pi 4 or 5. A USB
  Bluetooth adapter works too. Windows and WSL can't run it.
- The phone with the SIM, which can be any Android phone or an iPhone. Texts and contacts need a
  phone that offers Bluetooth message access (MAP) and phonebook access (PBAP). Android phones and
  iPhones do.
- An OpenAI-compatible model server for the conversation. For llama-server, the gateway turns
  thinking off on each request, so the voice answers without a pause.

## Install

1. Install BlueZ and its file-transfer service: `sudo apt install bluez bluez-obex python3-venv curl bzip2`.
2. Copy `infra/phone-gateway` to `/opt/rakazo-phone-gateway`.
3. Run `/opt/rakazo-phone-gateway/setup.sh`. It installs the Python packages and downloads about
   400 MB of speech models.
4. Pair the phone with `bluetoothctl`: `scan on`, `pair <address>`, `trust <address>`.
   - On the phone, allow access to **contacts** and **messages** for this computer.
   - On Android, these switches are in the device's settings under **Settings → Connections →
     Bluetooth**.
5. Create `/etc/rakazo/phone-gateway.env`:

   ```sh
   PHONE_ADDRESS=12:34:56:78:9A:BC        # the phone's Bluetooth address
   GATEWAY_TOKEN=replace-with-a-long-random-string
   CALL_MODEL_URL=http://192.168.1.20:8080/v1
   OWNER_NAME=Alex                        # the name the voice calls you by
   CALL_LANGUAGE=ko                       # ko, en, ja and others
   ```

   Optional settings:
   - `CALL_MODEL` and `CALL_MODEL_KEY`: the model name and key. Without `CALL_MODEL`, the
     server's first model is used.
   - `CALL_VOICE`: the voice, `0` to `9`.
   - `PORT`: the gateway's port, `8790` by default.
   - `ADAPTER`: the Bluetooth adapter, `hci0` by default.

6. Install and start the service:

   ```sh
   sudo cp /opt/rakazo-phone-gateway/rakazo-phone-gateway.service /etc/systemd/system/
   sudo systemctl enable --now rakazo-phone-gateway
   journalctl -u rakazo-phone-gateway -f   # "Hands-free link ... is up" once the phone connects
   ```

A desktop Linux with PipeWire already acts as a hands-free device, and the gateway can't register
while it does. Turn that role off in WirePlumber: set `bluez5.roles` to `[ a2dp_sink a2dp_source ]`.

On a Raspberry Pi's built-in Bluetooth, call audio goes to a pin instead of to the program. Route
it to the program after each boot with
`sudo hcitool cmd 0x3f 0x1c 0x01 0x02 0x00 0x01 0x01`, or use a USB adapter instead.

## Connect it to Rakazo

1. The gateway is on your private network, so the server must allow private MCP endpoints. Add
   `MCP_ALLOW_PRIVATE_ENDPOINT=true` to the server's `.env` and restart it. See
   [Tools and integrations](./self-host-integrations.md#mcp-servers).
2. In **Integrations**, choose **+** → **MCP server**:
   - Address: `http://<gateway address>:8790/mcp`.
   - Authentication: **Bearer token**, with your `GATEWAY_TOKEN`.
3. Ask a bot something like "text Mom that I'll be late" or "call the restaurant and book a table
   for two at seven".

The bot uses three tools: **find_contact**, **send_text_message** and **place_call**. Texts and
calls send something out, so under [**Ask**](./approvals.md) the bot asks you before each one.
**Always allow** on the card stops it asking.
