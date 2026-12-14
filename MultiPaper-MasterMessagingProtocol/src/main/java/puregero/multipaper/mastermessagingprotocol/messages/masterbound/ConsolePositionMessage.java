// SPDX-License-Identifier: GPL-3.0-only
// Added 2026-12-14 for opt-in console telemetry.
package puregero.multipaper.mastermessagingprotocol.messages.masterbound;

import puregero.multipaper.mastermessagingprotocol.ExtendedByteBuf;
import java.util.UUID;

public final class ConsolePositionMessage extends MasterBoundMessage {
    public final UUID id;
    public final String name;
    public final String world;
    public final int x, y, z;

    public ConsolePositionMessage(UUID id, String name, String world, int x, int y, int z) {
        this.id = id;
        this.name = name;
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public ConsolePositionMessage(ExtendedByteBuf in) {
        this(in.readUUID(), in.readString(), in.readString(), in.readInt(), in.readInt(), in.readInt());
    }

    @Override
    public void write(ExtendedByteBuf out) {
        out.writeUUID(id);
        out.writeString(name);
        out.writeString(world);
        out.writeInt(x);
        out.writeInt(y);
        out.writeInt(z);
    }

    @Override
    public void handle(MasterBoundMessageHandler handler) {
        handler.handle(this);
    }
}
