package mindustry.desktop.steam;

import arc.Core;
import arc.util.*;
import mindustry.coop.*;
import mindustry.core.Version;
import mindustry.gen.*;
import mindustry.net.*;
import steamworks.*;
import steamworks.SteamMatchmaking.*;
import steamworks.SteamNetworkingSockets.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

import static mindustry.Vars.*;

/** The desktop process stays a local client. This lobby and its peers outlive host travel. */
final class CoopSteam implements CoopHost.Lobby{
    private final SNet net;
    private final Map<Integer, Peer> peers = new HashMap<>();
    private Socket socket;
    private SteamID lobby;
    private boolean creating;

    CoopSteam(SNet net){
        this.net = net;
    }

    boolean hosting(){
        return socket != null || creating;
    }

    @Override public void open(){
        if(hosting() || !CoopHost.steamHosting()) return;
        socket = net.snet.createListenSocketP2P(0);
        if(socket == null || !socket.isValid()){
            socket = null;
            ui.showInfo("Не удалось открыть соединение Steam. Кампания доступна на этом ПК.");
            return;
        }
        creating = true;
        net.smat.createLobby(LobbyType.FriendsOnly, 16);
    }

    void created(SteamResult result, SteamID id){
        creating = false;
        if(result != SteamResult.OK || socket == null || !CoopHost.steamHosting()){
            if(result == SteamResult.OK) net.smat.leaveLobby(id);
            close();
            if(CoopHost.steamHosting()) ui.showInfo("Лобби Steam недоступно: " + result + ". Попробуйте пригласить ещё раз.");
            return;
        }
        lobby = id;
        var m = net.smat;
        m.setLobbyData(id, "hidden", "true");
        m.setLobbyData(id, "name", player.name);
        m.setLobbyData(id, "mapname", "Infinity • Серпуло");
        m.setLobbyData(id, "version", Integer.toString(Version.build));
        m.setLobbyData(id, "versionType", Version.type);
        m.setLobbyData(id, "infinity-coop", CoopSession.steamProtocol);
        m.setLobbyData(id, "gamemode", "survival");
        Log.info("Infinity Steam campaign lobby ready");
    }

    @Override public void invite(){
        if(lobby != null){
            net.friends.activateGameOverlayInviteDialog(lobby);
        }else{
            if(!hosting()) open();
            ui.showInfoToast("Лобби Steam создаётся. Повторите приглашение через несколько секунд.", 4f);
        }
    }

    @Override public void travel(int index){
        net.travelCampaign(index);
    }

    @Override public void close(){
        for(Peer peer : peers.values()) peer.close();
        peers.clear();
        if(socket != null) net.snet.closeListenSocket(socket);
        socket = null;
        if(lobby != null) net.smat.leaveLobby(lobby);
        lobby = null;
    }

    boolean member(SteamID user){
        if(lobby == null || !CoopHost.steamHosting()) return false;
        for(int i = 0; i < net.smat.getNumLobbyMembers(lobby); i++){
            if(user.equals(net.smat.getLobbyMemberByIndex(lobby, i))) return true;
        }
        return false;
    }

    boolean changed(SteamID id, SteamID user, ChatMemberStateChange change){
        if(!id.equals(lobby)) return false;
        if(change != ChatMemberStateChange.Entered){
            if(user.equals(SVars.user.user.getSteamID())) close();
            else{
                var peer = peers.remove(user.getAccountID());
                if(peer != null) peer.close();
            }
        }
        return true;
    }

    void connection(Connection connection, SteamID user, ConnectionState state, ConnectionState previous){
        int account = user.getAccountID();
        if(state == ConnectionState.Connecting){
            if(!member(user)){
                net.snet.closeConnection(connection, 0, false);
                return;
            }
            net.snet.setConnectionConfigValue(connection, SteamNetworkingConfigValue.SendRateMax, 1024 * 1024);
            if(net.snet.acceptConnection(connection) != SteamResult.OK) net.snet.closeConnection(connection, 0, false);
        }else if(state == ConnectionState.Connected && previous != ConnectionState.Connected){
            if(!member(user)){
                net.snet.closeConnection(connection, 0, false);
                return;
            }
            var peer = new Peer(user, connection);
            var old = peers.put(account, peer);
            if(old != null) old.close();
            Threads.daemon("Steam campaign peer", peer::run);
        }else if(state == ConnectionState.ClosedByPeer || state == ConnectionState.ProblemDetectedLocally){
            var peer = peers.get(account);
            if(peer != null && peer.connection.equals(connection)){
                peers.remove(account);
                peer.close();
            }else net.snet.closeConnection(connection, 0, false);
        }
    }

    private final class Peer{
        final Connection connection;
        final SteamID user;
        final SNet.SteamConnection output;
        volatile boolean closed;

        Peer(SteamID user, Connection connection){
            this.connection = connection;
            this.user = user;
            output = net.new SteamConnection(user, connection){
                @Override public void close(){ Peer.this.close(); }
            };
        }

        void send(ByteBuffer bytes){
            if(closed) return;
            byte type = bytes.get(bytes.position());
            boolean snapshot = type == Net.getPacketClassId(EntitySnapshotCallPacket.class) ||
                type == Net.getPacketClassId(StateSnapshotCallPacket.class) ||
                type == Net.getPacketClassId(BlockSnapshotCallPacket.class);
            output.send(bytes, !snapshot);
        }

        void run(){
            long start = System.nanoTime();
            ByteBuffer input = ByteBuffer.allocateDirect(16384);
            boolean joined = false;
            try(var local = new CoopRelay(this::send)){
                while(!closed){
                    int length = net.snet.receiveMessageOnConnection(connection, input.clear());
                    if(length < 0 || length > input.capacity()) throw new IOException("Steam receive failure");
                    if(length > 0){
                        input.position(0).limit(length);
                        if(!joined){
                            int index = CoopRelay.destination(input);
                            if(index == -1) index = CoopHost.first();
                            if(!CoopHost.canRoute(index)) throw new IOException("Sector unavailable");
                            local.connect(index, user.getAccountID(), input);
                            joined = true;
                        }else local.receive(input);
                    }
                    if(joined && !local.connected()) break;
                    if(!joined && System.nanoTime()-start > 15000000000L) break;
                    output.pollWrites();
                    if(length == 0) Thread.sleep(5);
                }
            }catch(Exception e){
                if(!closed) Log.warn("Campaign relay closed: @", e);
            }finally{
                Core.app.post(() -> {
                    peers.remove(user.getAccountID(), this);
                    close();
                });
            }
        }

        void close(){
            if(closed) return;
            closed = true;
            net.snet.closeConnection(connection, 0, false);
        }
    }
}
