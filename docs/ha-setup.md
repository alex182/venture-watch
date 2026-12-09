# Setting up Home Assistant for Venture Watch

The Venture Watch app connects to your Home Assistant over its WebSocket API. You don't need an integration or add-on in Home Assistant. You need two things:

1. a **long-lived access token**, so the app can sign in;
2. a **script** that sends notifications to the watch, which your automations call.

## 1. Create a long-lived access token

1. In Home Assistant, select your **profile** (your name, bottom left).
2. Open the **Security** tab.
3. Under **Long-lived access tokens**, select **Create token**. Name it `Venture Watch`.
4. Copy the token. Home Assistant shows it only once.
5. In the app, open **Settings**. Enter your Home Assistant address, for example `https://homeassistant.local:8123`, paste the token, and select **Save**, then **Test connection**.

The app keeps the token encrypted on the phone (Android Keystore). It never shows the token again or writes it to logs. To revoke it, delete it on the same Security tab.

A token can do anything your user can do in Home Assistant. If you want to limit that, create a separate non-admin user for the watch and make the token as that user.

## 2. Add the notify script

Add this to `scripts.yaml`. In the UI, go to **Settings → Automations & scenes → Scripts → Add script**, then use **⋮ → Edit in YAML**.

```yaml
notify_watch:
  alias: Notify watch
  description: >-
    Send a notification to the Venture Watch. Fires the event
    venture_watch_notify, which the companion app listens for.
  mode: queued
  fields:
    title:
      description: Short title (the watch shows up to 32 characters)
      required: true
      example: Front door
      selector: {text: {}}
    message:
      description: Body text (the watch shows up to 160 characters)
      required: true
      example: The front door was opened
      selector: {text: {multiline: true}}
    priority:
      description: low, normal or high. The watch vibrates for normal and high.
      default: normal
      selector:
        select:
          options: [low, normal, high]
    tag:
      description: Optional. A new notification with the same tag replaces the old one.
      example: front_door
      selector: {text: {}}
  sequence:
    - event: venture_watch_notify
      event_data:
        title: "{{ title }}"
        message: "{{ message }}"
        priority: "{{ priority | default('normal') }}"
        tag: "{{ tag | default('') }}"
```

To remove a notification from the watch again, also add this script:

```yaml
clear_watch_notification:
  alias: Clear watch notification
  mode: queued
  fields:
    tag:
      description: The tag the notification was sent with
      required: true
      selector: {text: {}}
  sequence:
    - event: venture_watch_notify
      event_data:
        clear: true
        tag: "{{ tag }}"
```

## 3. Example automation: front door opened

```yaml
- alias: Front door opened → watch
  triggers:
    - trigger: state
      entity_id: binary_sensor.front_door
      to: "on"
  actions:
    - action: script.notify_watch
      data:
        title: Front door
        message: "Front door opened at {{ now().strftime('%H:%M') }}"
        priority: high
        tag: front_door

- alias: Front door closed → clear the watch notification
  triggers:
    - trigger: state
      entity_id: binary_sensor.front_door
      to: "off"
  actions:
    - action: script.clear_watch_notification
      data:
        tag: front_door
```

Replace `binary_sensor.front_door` with your own sensor. You can test the script under **Developer tools → Actions**: choose `script.notify_watch`, fill in a title and a message, and select **Perform action**.

## The event

Both scripts fire the event `venture_watch_notify`. The app subscribes to it while it's connected. You can also fire the event yourself, for example from another automation or from Node-RED.

| Field | Type | Meaning |
|---|---|---|
| `title` | text | Shown in large type. Shortened to 32 characters, ending in "…". If it's empty, "Home Assistant" is used. |
| `message` | text | The body. Shortened to 160 characters. (`body` is accepted too.) |
| `priority` | `low`, `normal` or `high` | `low` is silent. `normal` vibrates once. `high` vibrates longer, or repeats. The default is `normal`. |
| `tag` | text, optional | A new notification with the same tag replaces the old one, on the watch and in the app's queue. Empty means no tag. |
| `clear` | `true`, optional | With `tag`: removes notifications with that tag instead of showing one. |

The watch shows the time Home Assistant fired the event, not the time the notification arrived. That matters for notifications that had to wait.

## When the watch is out of range

If the watch isn't connected, the app keeps notifications and sends them, oldest first, as soon as the watch reconnects. It keeps up to 20, for 30 minutes by default. You can change the time in the app under **Settings → Watch notifications**. Older ones are dropped. The queue survives an app restart.

The app has to be running to receive events. **Keep the watch connected** on the app's Home tab is on by default, so the app stays connected in the background after you open it once. Leave it on. **Settings → Watch notifications → Also show on this phone** also shows each notification as a normal phone notification.

## Lights, switches and locks

In the app's **Lights** tab you can put lights (`light.*`), switches (`switch.*`) and door locks (`lock.*`) on the watch, up to 8 in total. The app calls `light.toggle` and `switch.toggle` / `turn_on` / `turn_off`, and `lock.lock` / `lock.unlock`. Your token's user needs permission for those.

Unlocking from the watch takes two presses: the first shows "Press again", and a second within 5 seconds unlocks. Locking takes one press. To allow only locking from the watch, turn off **Settings → Locks → Allow unlocking from the watch**. Locks that need a code in Home Assistant aren't supported yet: the watch shows "Not sent".

The dev Home Assistant has a fake **Front Door** lock and a fake **Coffee Maker** switch for testing (`ha-dev/config/template.yaml`).

## Cameras on the watch

The watch's Cameras app shows every `camera.*` entity in Home Assistant, up to 12, sorted by name. Nothing to set up: the app fetches each picture from `/api/camera_proxy/<entity>` with the same token, when the watch asks for one. The dev Home Assistant gets a test camera, `camera.test_camera` (a Local File camera showing `ha-dev/config/cameras/test_camera.jpg`), from `scripts/ha_test_camera.py`; `configuration.yaml` allows that folder with `allowlist_external_dirs`.

## Weather on the watch

The watch's clock screen can show the current weather and a short forecast (today and the next day, with highs and lows). Tap the weather on the watch for 7 days, and tap a day for its hourly forecast. In the app, go to **Settings → Weather on the watch** and pick a Home Assistant `weather.*` entity, or **None**. The app lists every weather entity Home Assistant has. If there are none, add a weather integration first, such as Met.no. The forecast comes from the `weather.get_forecasts` service: daily, which every current weather integration supports, and hourly, which most do (Met.no gives about 2 days of hours). Days without hours show "No hourly forecast" on the watch. The app fetches it when it connects and then every 30 minutes. Current conditions update as soon as the entity changes. Below the list, the app shows exactly what it sent to the watch.

The dev Home Assistant has a template weather entity, `weather.dev_weather` (Partly cloudy, 21 °C, with 3 fixed forecast days), for testing.
