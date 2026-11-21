# Not Enough Bandwidth Fabric

Fabric mod that compresses play-phase traffic with compact headers, zstd aggregation, and a delayed chunk cache. It is a 2026 modification of the NeoForge mod [Not Enough Bandwidth](https://github.com/USS-Shenzhou/NotEnoughBandwidth) by USS_Shenzhou.

## Additional fixes shipped by this port

- **Terminal packets bypass aggregation.** The configuration-to-play handshake packet is no longer delayed to the aggregation worker; `ProtocolSwapHandler` needs it to pass through `PacketEncoder` synchronously, otherwise the following `setupOutboundProtocol` task has nowhere to go and the client is disconnected with "network protocol error" (observed in roughly 8% of joins before the fix).
- **Atlas animation no longer races the first frame.** In a development environment Minecraft 26.2 can crash in the loading screen with `Missing uniform Globals (should be UNIFORM_BUFFER)` when texture-atlas animations tick before `GlobalSettingsUniform` exists (more mods means a longer startup window). `TextureAtlasMixin` skips atlas ticking until the global uniform is ready.

## Copyright and License

Copyright © 2025 USS_Shenzhou  
Copyright © 2026 NMB Court Team

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

The complete license text is [`LICENSE.txt`](LICENSE.txt). The published jar includes that text as `LICENSE.txt_notenoughbandwidth`.

### Additional Permissions

a) As a game player, when you load and play this program in Minecraft, this license automatically grants you all rights necessary, which are not covered in the GPL-3.0 license, or are prohibited by the GPL-3.0 license, for the normal loading and playing of this program in Minecraft. In case of conflicts between the GPL-3.0 license and the Minecraft EULA or other Mojang/Microsoft terms, the latter shall prevail.

The bundled zstd-jni library is under the BSD-2-Clause license in [`LICENSE.zstd-jni`](src/main/resources/LICENSE.zstd-jni). The published jar includes that file as `LICENSE.zstd-jni`.
