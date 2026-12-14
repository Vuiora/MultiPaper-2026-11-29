// SPDX-License-Identifier: GPL-3.0-only
// Added 2026-12-13 for cooperative chunk migration.
package puregero.multipaper.mastermessagingprotocol.messages.masterbound;

import puregero.multipaper.mastermessagingprotocol.ExtendedByteBuf;

public class CompleteChunkMigrationMessage extends MasterBoundMessage {

    public final String world;
    public final int cx;
    public final int cz;
    public final long ticket;

    public CompleteChunkMigrationMessage(String world, int cx, int cz, long ticket) {
        this.world = world;
        this.cx = cx;
        this.cz = cz;
        this.ticket = ticket;
    }

    public CompleteChunkMigrationMessage(ExtendedByteBuf byteBuf) {
        world = byteBuf.readString();
        cx = byteBuf.readInt();
        cz = byteBuf.readInt();
        ticket = byteBuf.readLong();
    }

    @Override
    public void write(ExtendedByteBuf byteBuf) {
        byteBuf.writeString(world);
        byteBuf.writeInt(cx);
        byteBuf.writeInt(cz);
        byteBuf.writeLong(ticket);
    }

    @Override
    public void handle(MasterBoundMessageHandler handler) {
        handler.handle(this);
    }
}
