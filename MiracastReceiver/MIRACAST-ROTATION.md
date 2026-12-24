# Miracast rotation and resolution negotiation

The player's rotate button keeps the shared floating icon and four-second auto-hide. Miracast stores its own manual angle and final orientation and restores them after reconnecting, without affecting AirPlay's angle.

At the next RTSP M3 capability query, the receiver reads the real resolution of its current display mode: long side x short side for landscape, short side x long side after a 90° / 270° rotation. A video mode must satisfy the hardware H.264 decoder's size, frame rate, High Profile and Level limits. If the native size is not supported, it falls back proportionally.

Custom resolutions use Microsoft's WFD extensions and are returned only when the sender asks for them:

- `microsoft_custom_video_formats`: width, height and refresh rate, each as four hexadecimal digits.
- `wfdx_video_formats`: uses the extended field widths and matching H.264 Level, for modes above the original Level 4.2 limit.
- The standard `wfd_video_formats` keeps the 1080p60 / 1080p30 / 720p60 fallbacks. Senders that do not ask for extensions do not receive them.

Rotating does not disconnect the current session. Stop casting and reconnect to negotiate again. The sender may choose a standard fallback; whether it uses a custom portrait resolution depends on its support and choice, and not every Android phone supports the Microsoft extensions.

In the log, `WFD: custom receive declaration` is what the receiver offered and `WFD: negotiated custom mode` is what the sender chose in M4. An M4 choice that was not offered or is malformed gets a 400 response, so an unsupported mode is never decoded.

Protocol references:

- [Microsoft custom video formats](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/e886ba33-f731-4f01-ba5f-6e9204804865)
- [Extended video formats](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/584aadfe-f0db-4dec-9612-6a1d7bae1b77)
- [Extended fields and Level bitmap](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/5806ab5b-10de-4aa7-90b2-72d5293c28a3)

Tests cover native and rotated sizes, proportional fallback, hardware limits, Level macroblock limits, extended field encoding, real M3 response bytes, fallback for older senders and rejection of invalid M4 choices. Whether a real sender chooses a portrait mode still needs device testing.
