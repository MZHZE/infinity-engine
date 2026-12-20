package mindustry.coop;

import arc.net.*;
import mindustry.net.ArcNetProvider.PacketSerializer;
import mindustry.net.Net;
import mindustry.net.Packets.ConnectPacket;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.Consumer;

/** One authenticated Steam peer to one local sector. Never decode game state in the host client. */
public final class CoopRelay implements AutoCloseable{
    public static final int magic = 0x494e4601;
    private final Client client;
    private volatile boolean closed;

    public CoopRelay(Consumer<ByteBuffer> forward){
        client = new Client(65536, 25000, new PacketSerializer(){
            @Override public Object read(ByteBuffer input){
                if(input.get(input.position()) == -2) return super.read(input);
                return ByteBuffer.allocate(input.remaining()).put(input).flip();
            }
        });
        client.addListener(new NetListener(){
            @Override public void received(Connection connection, Object object){
                if(!closed && object instanceof ByteBuffer data) forward.accept(data);
            }
            @Override public void disconnected(Connection connection, DcReason reason){
                closed = true;
            }
        });
    }

    /** Only the destination index comes from the wire. The account comes from Steam. */
    public static int destination(ByteBuffer data) throws IOException{
        if(data.remaining() < 12 || data.getInt() != magic) throw new IOException("Incompatible Steam campaign");
        int index = data.getInt();
        if(data.get(data.position()) != Net.getPacketClassId(ConnectPacket.class)) throw new IOException("Expected join");
        return index;
    }

    public void connect(int index, int account, ByteBuffer first) throws IOException{
        int port = CoopSession.port + index;
        client.start();
        client.connect(5000, "127.0.0.1", port, port);
        var join = ByteBuffer.allocate(first.remaining()+6);
        join.put((byte)-2).put((byte)5).putInt(account).put(first).flip();
        if(client.sendTCP(join) <= 0) throw new IOException("Sector connection failed");
    }

    public boolean connected(){
        return !closed && client.isConnected();
    }

    public void receive(ByteBuffer data) throws IOException{
        // Never allow a peer to supply a local transport/identity envelope.
        if(data.remaining() < 4 || data.get(data.position()) == -2 || client.sendTCP(data) <= 0)
            throw new IOException("Invalid sector frame or closed connection");
    }

    @Override public void close(){
        closed = true;
        client.stop();
        try{ client.dispose(); }catch(IOException ignored){}
    }
}
