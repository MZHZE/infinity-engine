package mindustry.coop;

import arc.*;
import arc.backend.sdl.*;
import arc.struct.Seq;
import mindustry.*;
import mindustry.content.*;
import mindustry.gen.*;
import mindustry.type.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.*;
import java.nio.ByteBuffer;
import mindustry.net.*;
import mindustry.net.Packets.*;

import static mindustry.Vars.*;

public class NetworkCheck extends ClientLauncher{
    static int id;
    static Path folder;
    static boolean restore, planet;
    static String modPath;
    boolean imported = Files.exists(folder.getParent().resolve("imported"));
    int frame, stage, copper, buildX, buildY;
    long after;
    double initial;
    int moves;

    public static void main(String[] args){
        id = Integer.parseInt(args[0]);
        folder = Path.of(args[1]);
        planet = args[2].equals("planet");
        restore = planet || args[2].equals("restore");
        modPath = args.length >= 4 ? args[3] : null;
        System.setProperty("mindustry.data.dir",new File("profile").getAbsolutePath());
        var cfg = new SdlConfig();
        cfg.width=1152;cfg.height=720;cfg.initialVisible=false;cfg.disableAudio=true;cfg.title="Coop network test";
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ru"));
        new Thread(()->{try{Thread.sleep(90000);}catch(Exception e){}System.exit(8);}).start();
        new SdlApplication(new NetworkCheck(),cfg);
    }

    @Override public Seq<arc.files.Fi> getWorkshopContent(Class<? extends Publishable> type){
        var mods = new Seq<arc.files.Fi>();
        if(type == mindustry.mod.Mods.LoadedMod.class && modPath!=null) mods.add(new arc.files.Fi(modPath));
        return mods;
    }

    // Exercise the real relay and worker transport without requiring Steam accounts.
    // Only the delivery of the Steam datagrams and the lobby callbacks are substituted.
    static class TestLobby implements CoopHost.Lobby{
        public void open(){
            if(CoopHost.first() != 0 || CoopHost.canRoute(-1) || CoopHost.canRoute(999))
                throw new AssertionError("Invalid entry");
        }
        public void close(){}
        public void invite(){}
        public void travel(int index){ mindustry.core.NetClient.connect("127.0.0.1", CoopSession.port+index); }
    }

    @Override public Net.NetProvider getNet(){
        if(!restore || id==0) return new ArcNetProvider();
        return new ArcNetProvider(){
            CoopRelay relay;
            int dest;
            final PacketSerializer wire = new PacketSerializer();
            @Override public void connectClient(String address, int port, Runnable success){
                dest = port-CoopSession.port;
                CoopClient.steamConnected(123, dest == id ? -1 : dest);
                Core.app.post(() -> {
                    success.run();
                    var connect = new Connect();
                    connect.addressTCP = "steam:123";
                    net.handleClientReceived(connect);
                });
            }
            @Override public void sendClient(Object packet, boolean reliable){
                try{
                    var data = ByteBuffer.allocate(16384);
                    if(packet instanceof ConnectPacket) data.putInt(CoopRelay.magic).putInt(dest);
                    wire.write(data, packet);
                    data.flip();
                    if(packet instanceof ConnectPacket){
                        int index = CoopRelay.destination(data);
                        var link = new CoopRelay[1];
                        relay = link[0] = new CoopRelay(bytes -> Core.app.post(() -> {
                            if(link[0] == relay) net.handleClientReceived((Packet)wire.read(bytes));
                        }));
                        relay.connect(index, 100000+id, data);
                    }else if(relay != null) relay.receive(data);
                }catch(IOException e){ throw new UncheckedIOException(e); }
            }
            @Override public void disconnectClient(){
                if(relay != null){
                    relay.close();
                    relay = null;
                    net.handleClientReceived(new Disconnect());
                }
            }
        };
    }

    double frozenTick;
    float frozenWave;
    void signal(String name) throws Exception{
        Files.writeString(folder.resolve(name),"1");
    }

    boolean ready(String name){
        return Files.exists(folder.resolve(name));
    }

    @Override public void update(){
        super.update();
        if(!Vars.clientLoaded) return;
        try{
            tick();
        }catch(Throwable failure){
            failure.printStackTrace();
            System.exit(2);
        }
    }

    void checkBackground() throws Exception{
        var dir=Files.createDirectories(folder.resolve("testdata"));
        var bg=new CoopBackground(dir,null);
        var info=new mindustry.game.SectorInfo();
        var core=(mindustry.world.blocks.storage.CoreBlock.CoreBuild) Blocks.coreShard.newBuilding().create(Blocks.coreShard,mindustry.game.Team.sharded);
        core.storageCapacity=20;
        info.hasCore=true;
        info.waves=false;
        info.attack=false;
        info.production.get(Items.copper,mindustry.game.SectorInfo.ExportStat::new).mean=0.25f;
        info.production.get(Items.lead,mindustry.game.SectorInfo.ExportStat::new).mean=-0.5f;
        core.items.set(Items.lead,3);
        bg.settle(info,core,3000);
        if(core.items.get(Items.copper)!=0 || core.items.get(Items.lead)!=2)throw new AssertionError("initial stock");
        bg.save(dir);
        bg=new CoopBackground(dir,dir);
        bg.settle(info,core,1000);
        if(core.items.get(Items.copper)!=1 || core.items.get(Items.lead)!=1)throw new AssertionError("fractional balances");
        info.waves=true;
        bg.settle(info,core,600000);
        info.waves=false;info.attack=true;
        bg.settle(info,core,600000);
        if(core.items.get(Items.copper)!=1 || core.items.get(Items.lead)!=1)throw new AssertionError("combat");
        info.attack=false;
        bg.settle(info,core,600000);
        if(core.items.get(Items.copper)!=20 || core.items.get(Items.lead)!=0)throw new AssertionError("capacity");
        core.items.set(Items.copper,0);
        bg.settle(info,core,1000);
        if(core.items.get(Items.copper)!=0)throw new AssertionError("phantom items");
        var roster=new CoopSession.Status[Planets.serpulo.sectors.size];
        var session=new CoopSession();
        session.format=CoopSession.planetFormat;
        session.ids=new int[roster.length];
        long now=System.currentTimeMillis();
        for(int i=0;i<roster.length;i++){
            var s=roster[i]=new CoopSession.Status();
            session.ids[i]=s.id=i;
            s.online=i>0;
            s.players="A, B\nC";
            s.wave=i+20;
            s.background=i%3==1;
            s.timestamp=now;
        }
        session.validate();
        String packet=CoopBackground.encode(roster,now);
        var next=CoopBackground.decode(packet);
        if(next.length!=roster.length || next[0].online || !next[1].background || !next[2].players.equals("A, B C"))throw new AssertionError("codec");
        session.format=CoopSession.version;
        try{session.validate();throw new AssertionError("old limit");}catch(IOException ok){}
        session.ids=new int[]{3,4,5,6,7,8};
        session.validate();
        session.ids=new int[]{3,3};
        try{session.validate();throw new AssertionError("duplicate");}catch(IOException ok){}
        System.out.println("PASS BALANCES, COMBAT, CAPACITY, RESUME, ROSTER "+next.length+", LEGACY");
    }


    long clock;
    void checkPlanet() throws Exception{
        if(stage == 1 && CoopClient.active()){
            if(!CoopClient.status(SectorPresets.saltFlats.sector).background) throw new AssertionError("not asleep");
            CoopHost.togglePause();
            stage = 2;
        }
        if(stage == 2 && state.isPaused() && CoopHost.paused()){
            clock = CoopBackground.now(CoopHost.latest());
            CoopClient.travel(SectorPresets.saltFlats.sector);
            stage = 3;
        }
        if(stage == 3 && CoopClient.active() && state.getSector() == SectorPresets.saltFlats.sector && state.isPaused()){
            if(clock != CoopBackground.now(CoopHost.latest())) throw new AssertionError("paused production");
            if(!CoopHost.canRoute(1)) throw new AssertionError("no route to woken base");
            CoopHost.togglePause();
            after = System.currentTimeMillis() + 1800;
            stage = 4;
        }
        if(stage == 4 && !state.isPaused() && System.currentTimeMillis() > after){
            if(clock >= CoopBackground.now(CoopHost.latest())) throw new AssertionError("clock did not resume");
            CoopClient.travel(SectorPresets.nuclearComplex.sector);
            stage = 5;
        }
        if(stage == 5 && CoopClient.active() && state.getSector() == SectorPresets.nuclearComplex.sector){
            netClient.disconnectQuietly();
            CoopHost.stop();
            stage = 6;
        }
        if(stage == 6 && !CoopHost.running()){
            System.out.println("PASS PLANET WAKE, PAUSED CLOCK, TRAVEL, RESUME");
            System.exit(0);
        }
    }

    void tick() throws Exception{
        frame++;
        if(frame % 240 == 0) System.out.println("WAIT "+stage+" "+state.getState()+" "+state.getSector()+" "+net.client()+" dialog="+(Core.scene.getDialog()!=null));
        if(frame==15){
            player.name("Player"+id);
            Core.settings.put("name",player.name);
            if(restore) CoopHost.lobby = new TestLobby();
            CoopClient.show();
            Core.scene.getDialog().hide(null);
            if(id==0){
                checkBackground();
                if(imported && !restore){
                    for(var preset: Seq.with(SectorPresets.nuclearComplex,SectorPresets.saltFlats,SectorPresets.frozenForest)){
                        System.out.println("IMPORT "+preset.name+" base="+preset.sector.hasBase()+" wave="+preset.sector.info.wave);
                        if(!preset.sector.hasBase())throw new AssertionError("Missing import "+preset.name);
                    }
                }
                if(restore){
                    if(planet){
                        // This profile was created by the previous stages. Exercise on-demand workers.
                        var file = CoopHost.latest().resolve("campaign.json");
                        var cfg = mindustry.io.JsonIO.read(CoopSession.class, Files.readString(file));
                        cfg.format = CoopSession.planetFormat;
                        Files.writeString(file, mindustry.io.JsonIO.write(cfg));
                    }
                    boolean before = steam;
                    steam = true;
                    try{CoopHost.launch(null, false, null, false, true);}
                    finally{steam = before;}
                }else CoopHost.launch(Seq.with(SectorPresets.nuclearComplex.sector,SectorPresets.saltFlats.sector,SectorPresets.frozenForest.sector),false);
            }
            stage=1;
        }
        if(planet){
            checkPlanet();
            return;
        }
        if(stage==1 && id>0 && ready("open")){
            CoopHost.join(id);
            stage=2;
        }
        if(stage<3 && CoopClient.active()){
            var expected = id==0 ? SectorPresets.nuclearComplex : id==1 ? SectorPresets.saltFlats : SectorPresets.frozenForest;
            if(state.getSector()!=expected.sector)throw new AssertionError(state.getSector());
            System.out.println("CONNECTED "+id+" "+expected.name+" tick="+state.tick+" roster="+CoopClient.label(expected.sector));
            var home = state.rules.defaultTeam.core();
            if(home==null)throw new AssertionError("No core");
            copper=home.items.get(Items.copper);
            var markers=folder.getParent().resolve("snapshot"+id);
            String snapshot=home.pos()+" "+home.block.name+" "+state.wave;
            System.out.println("WORLD buildings="+Groups.build.size()+" core="+snapshot+" copper="+copper+" research="+Blocks.conveyor.unlockedHost());
            if(!restore)Files.writeString(markers,snapshot);
            if(restore && !Files.readString(markers).equals(snapshot))throw new AssertionError("Changed core/wave");
            if(restore && !imported){
                String[] xy=Files.readString(folder.getParent().resolve("belt"+id)).split(",");
                buildX=Integer.parseInt(xy[0]);
                buildY=Integer.parseInt(xy[1]);
                if(world.tile(buildX,buildY).block()!=Blocks.conveyor)throw new AssertionError("lost belt");
                System.out.println("RESTORED BELT "+id+" "+buildX+","+buildY);
            }
            if(restore && !Blocks.conveyor.unlockedHost())throw new AssertionError("lost tech");
            if(CoopClient.owner() != (id==0)) throw new AssertionError("host permissions");
            if(id==0)signal("open");
            signal("arrived"+id);
            stage=3;
            initial=state.tick;
            ui.planet.show();
            after=System.currentTimeMillis()+900;
        }
        if(stage==3 && ready("arrived0") && ready("arrived1") && ready("arrived2") && System.currentTimeMillis()>after){
            if(!ready("resumed")){
                if(id==0 && !ready("pausing")){
                    signal("pausing");
                    CoopHost.togglePause();
                }
                if(!state.isPaused())return;
                if(!ready("paused"+id)){
                    frozenTick = state.tick;
                    frozenWave = state.wavetime;
                    signal("paused"+id);
                    after = System.currentTimeMillis()+1300;
                    return;
                }
                if(state.tick != frozenTick || state.wavetime != frozenWave)throw new AssertionError("simulation advanced during pause");
                signal("stable"+id);
                if(id==0 && ready("stable1") && ready("stable2")){
                    signal("resumed");
                    CoopHost.togglePause();
                }
                return;
            }
            if(!ready("stable"+id))throw new AssertionError("not paused");
            if(state.isPaused() || state.tick <= frozenTick)return;
            if(!ready("played"+id)){
                System.out.println("PASS PAUSE "+id+" tick="+frozenTick);
                signal("played"+id);
            }
            if(!ui.planet.isShown())throw new AssertionError("map not shown");
            if(!CoopClient.label(SectorPresets.saltFlats.sector).contains("Player1"))return;
            if(!CoopClient.label(SectorPresets.frozenForest.sector).contains("Player2"))return;
            if(!ready("requested"))System.out.println("MAP "+CoopClient.label(SectorPresets.frozenForest.sector));
            if(!restore && !imported){
                if(id==0){
                    if(!ready("requested")){
                        if(Blocks.conveyor.unlockedHost() || copper < 5)throw new AssertionError("cannot test conveyor");
                        System.out.println("RESEARCH "+CoopClient.owner()+" "+Blocks.conveyor.techNode.rootNode.content.name+" "+TechTree.all.indexOf(Blocks.conveyor.techNode));
                        CoopClient.research(Blocks.conveyor.techNode);
                        CoopClient.research(Blocks.conveyor.techNode);
                        signal("requested");
                    }
                    if(buildX==0 && state.rules.defaultTeam.items().get(Items.copper)!=copper-5)return;
                }
                if(!Blocks.conveyor.unlockedHost())return;
                if(player.dead())return;
                if(buildX==0){
                    System.out.println("TECH OK "+id+" copper="+state.rules.defaultTeam.items().get(Items.copper));
                    var home=state.rules.defaultTeam.core();
                    outer: for(int x=home.tile.x-6;x<=home.tile.x+6;x++){
                        for(int y=home.tile.y-6;y<=home.tile.y+6;y++){
                            if(world.tile(x,y).block()==Blocks.air && mindustry.world.Build.validPlace(Blocks.conveyor,player.team(),x,y,0)){
                                buildX=x;
                                buildY=y;
                                break outer;
                            }
                        }
                    }
                    if(buildX==0) throw new AssertionError("no tile");
                    control.input.isBuilding=true;
                    player.unit().addBuild(new mindustry.entities.units.BuildPlan(buildX,buildY,0,Blocks.conveyor));
                }
                if(world.tile(buildX,buildY).block()!=Blocks.conveyor)return;
                Files.writeString(folder.getParent().resolve("belt"+id),buildX+","+buildY);
                System.out.println("BUILT BELT "+id+" "+buildX+","+buildY);
            }
            signal("map"+id);
            stage=4;
        }
        if(stage==4 && ready("map0") && ready("map1") && ready("map2")){
            stage=5;
            if(id==0){
                var target=SectorPresets.saltFlats.sector;
                ui.planet.selectSector(target);
                boolean found=false;
                for(var element : ui.planet.sectorTop.getChildren()){
                    if(element instanceof arc.scene.ui.TextButton button){
                        button.fireClick();
                        found=true;
                        break;
                    }
                }
                if(!found) throw new AssertionError("no travel button");
            }else ui.planet.hide();
        }
        if(stage>=5 && stage<12 && id!=0 && (!net.client() || !state.isGame() || state.tick < initial-10))throw new AssertionError("reloaded by travel");
        if(stage==5 && CoopClient.active() && ((state.getSector()==SectorPresets.saltFlats.sector && Groups.player.size()==2) || (id==2 && ready("together0")))){
            System.out.println("TOGETHER id="+id+" sector="+state.getSector().id+" players="+Groups.player.size()+" tick="+state.tick+" before="+initial);
            signal("together"+id);
            stage=6;
        }
        if(stage==6 && ready("together0") && ready("together1") && ready("together2")){
            if(id==0)CoopClient.travel(SectorPresets.nuclearComplex.sector);
            stage=7;
        }
        if(stage==7 && id==0 && CoopClient.active() && state.getSector()==SectorPresets.nuclearComplex.sector){
            if(state.tick<initial+30)throw new AssertionError("empty sector didn't advance");
            if(!imported && world.tile(buildX,buildY).block()!=Blocks.conveyor)throw new AssertionError("belt missing on return");
            System.out.println("RETURN "+state.tick);
            if(++moves<4){
                stage=10;
                after=System.currentTimeMillis()+800;
                return;
            }
            signal("back");
            stage=8;
        }
        if(stage==10 && System.currentTimeMillis()>after){
            CoopClient.travel(SectorPresets.saltFlats.sector);
            stage=11;
        }
        if(stage==11 && CoopClient.active() && state.getSector()==SectorPresets.saltFlats.sector && Groups.player.size()==2){
            CoopClient.travel(SectorPresets.nuclearComplex.sector);
            stage=7;
        }
        if(restore && stage>=7 && ready("back") && !ready("guest-returned")){
            if(id==1){
                if(stage==7){
                    CoopClient.travel(SectorPresets.nuclearComplex.sector);
                    stage=12;
                }else if(stage==12 && CoopClient.active() && state.getSector()==SectorPresets.nuclearComplex.sector){
                    CoopClient.travel(SectorPresets.saltFlats.sector);
                    stage=13;
                }else if(stage==13 && CoopClient.active() && state.getSector()==SectorPresets.saltFlats.sector){
                    System.out.println("PASS RELAY TRAVEL");
                    signal("guest-returned");
                }
            }
            return;
        }
        if(stage>=7 && ready("back")){
            if(id!=0){
                netClient.disconnectQuietly();
                System.out.println("PASS "+id);
                System.exit(0);
            }else if(stage==8){
                netClient.disconnectQuietly();
                CoopHost.stop();
                stage=9;
            }else if(!CoopHost.running()){
                System.out.println("PASS HOST");
                System.exit(0);
            }
        }
    }
}
