package mindustry.coop;

import arc.Core;
import arc.Events;
import arc.Settings;
import arc.files.Fi;
import arc.mock.*;
import arc.struct.Seq;
import arc.util.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.io.JsonIO;
import mindustry.mod.*;
import mindustry.net.Net;
import mindustry.type.*;
import mindustry.ui.Fonts;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;

import static mindustry.Vars.*;
import static mindustry.coop.CoopSession.*;

/** One ordinary ArcNet server and one independent simulation per sector. */
public final class CoopWorker{
    public static boolean active, local, viaSteam;
    static CoopBackground background;
    private static volatile boolean sleeping;
    private static long lastOccupied;
    private static final java.util.Map<Integer, Long> nextRequest = new java.util.HashMap<>();
    static boolean[] bases, captured;
    private static volatile boolean stop;
    private static boolean dirty;
    private static final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();

    public static boolean hasBase(Sector sector){
        return sector.planet == Planets.serpulo && (sector == state.getSector() ?
            !state.gameOver && state.rules.defaultTeam.core() != null : bases[sector.id]);
    }

    public static boolean captured(Sector sector){
        return sector.planet == Planets.serpulo && captured[sector.id];
    }

    public static void main(String[] args){
        try{
            Path run = Path.of(args[0]);
            int index = Integer.parseInt(args[1]);
            var watchdog = new Thread(() -> {
                try{ System.in.read(); }catch(IOException ignored){}
                stop = true;
            }, "Campaign parent");
            watchdog.setDaemon(true);
            watchdog.start();
            start(run, index);
            System.exit(0);
        }catch(Throwable failure){
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void start(Path run, int index) throws Exception{
        Path root = run.getParent();
        Core.app = new MockApplication(){
            @Override public void post(Runnable runnable){ tasks.add(runnable); }
        };
        Core.files = new MockFiles();
        Core.graphics = new MockGraphics(){
            @Override public float getDeltaTime(){ return 1f / 60f; }
        };
        Core.audio = new MockAudio();
        Core.input = new MockInput();
        Core.settings = new Settings();
        active = headless = true;
        loadLocales = false;
        Version.init();
        var session = JsonIO.read(CoopSession.class, Files.readString(run.resolve("session.json")));
        viaSteam = session.viaSteam;
        local = viaSteam || !session.lan;
        var modFiles = new Seq<Fi>();
        for(String path : session.mods) modFiles.add(new Fi(path));
        platform = new Platform(){
            @Override public Seq<Fi> getWorkshopContent(Class<? extends Publishable> type){
                return type == Mods.LoadedMod.class ? modFiles : new Seq<>();
            }
        };
        net = new Net(platform.getNet());
        Core.settings.setDataDirectory(Core.files.local("data/"));
        Vars.loadSettings();
        Vars.init();
        UI.loadColors();
        Fonts.loadContentIconsHeadless();
        content.createBaseContent();
        mods.loadScripts();
        content.createModContent();
        content.init();
        mods.loadModPatches();
        if(mods.hasContentErrors()) throw new IOException("Campaign mod load failed");
        Vars.bases.load();
        session.validate();
        bases = new boolean[Planets.serpulo.sectors.size];
        captured = new boolean[bases.length];
        Planets.serpulo.campaignRules = JsonIO.read(CampaignRules.class, Files.readString(root.resolve("rules.json")));
        logic = new Logic();
        netServer = new NetServer();
        netServer.init();
        mods.eachClass(Mod::init);
        Events.fire(new ServerLoadEvent());
        logic.reset();
        Time.setDeltaProvider(() -> 1f);
        var progress = new CoopProgress(root);
        progress.sync(null, null);
        progress.install();
        Sector here = sector(session.ids[index]);
        Path dir = Files.createDirectories(root.resolve("" + here.id));
        try(var channel = FileChannel.open(dir.resolve("sector.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock = channel.tryLock()){
            if(lock == null) throw new IOException("Sector already running");
            if(session.planetMode()){
                background=new CoopBackground(root,CoopBackground.current(dir));
                installWake(run,index,session);
            }
            if(restore(dir, here)){
                state.set(GameState.State.playing);
                state.gameOver = state.rules.defaultTeam.core() == null;
            }else{
                // These presets start without a launch dialog. Use the standard starting cargo.
                var loadout = new ItemSeq();
                for(var item : state.rules.loadout) loadout.add(item.item, item.amount);
                universe.updateLaunchResources(loadout);
                world.loadSector(here);
                logic.play();
            }
            if(background!=null) background.update(false);
            if(state.getSector() != here) throw new IOException("Unexpected sector");
            int listen = CoopSession.port + index;
            Core.settings.put("port", listen);
            Core.settings.put("name", "Infinity / Serpulo " + here.id);
            net.host(listen);
            if(here.preset != null) here.preset.unlock();
            Events.on(SectorCaptureEvent.class, event -> dirty = true);
            Events.on(GameOverEvent.class, event -> {
                dirty = true;
                try{ publish(run.resolve(index + ".lost"), "lost"); }
                catch(IOException error){ Log.warn("Cannot mark lost sector: @", error); }
            });
            Events.on(PlayerLeave.class, event -> dirty = true);
            progress.sync(null, null);
            checkpoint(dir, here, false);
            if(state.gameOver) publish(run.resolve(index + ".lost"), "lost");
            publish(run.resolve(index + ".ready"), "" + here.id);
            while(!stop && !Files.exists(run.resolve("play"))) Thread.sleep(50);
            long next = System.nanoTime();
            lastOccupied=System.currentTimeMillis();
            boolean occupied=!Groups.player.isEmpty();
            int clockTicks=0;
            int ticks = 0;
            boolean paused = Files.exists(run.resolve("paused"));
            Path pauseFlag = run.resolve("paused");
            while(!stop){
                for(Runnable r; (r = tasks.poll()) != null;) r.run();
                Time.updateGlobal();
                if(ticks % 6 == 0) paused = Files.exists(pauseFlag);
                // Networking and the world directory must keep ticking during a pause.
                boolean present = !Groups.player.isEmpty();
                boolean full = present || (background == null && !state.rules.waves && !state.rules.attackMode);
                state.set(paused || !full || state.gameOver ? GameState.State.paused : GameState.State.playing);
                if(background!=null && (full!=occupied || ++clockTicks>=60)){
                    background.update(occupied);
                    clockTicks=0;
                    occupied=full;
                }
                boolean simulate = state.isPlaying();
                if(simulate){
                    asyncCore.begin();
                    logic.update();
                }
                netServer.update();
                if(simulate) asyncCore.end();
                if(ticks % 60 == 0){
                    if(background!=null){
                        long now=System.currentTimeMillis();
                        if(full) lastOccupied=now;
                        // Port zero remains available as the LAN entry. The simulation still sleeps there.
                        if(index>0 && !full && now-lastOccupied>30000L && !net.getConnections().iterator().hasNext()){
                            Path lease=run.resolve(index+".lease");
                            if(!Files.exists(lease) || now-Long.parseLong(Files.readString(lease))>30000L){
                                sleeping=true;
                                Files.deleteIfExists(run.resolve(index + ".ready"));
                                broadcast(run,index,session);
                                break;
                            }
                        }
                    }
                    progress.sync(null, null);
                    broadcast(run, index, session);
                }
                if(++ticks % 3600 == 0 || (dirty && ticks % 60 == 0)){
                    checkpoint(dir, here, false);
                    dirty = false;
                }
                next += 1_000_000_000L / 60;
                long wait = next - System.nanoTime();
                if(wait < -250_000_000L) next = System.nanoTime();
                else if(wait > 0) LockSupport.parkNanos(wait);
            }
            if(background!=null) background.update(occupied);
            net.closeServer();
            progress.sync(null, null);
            checkpoint(dir, here, false);
            System.out.println("Saved sector " + here.id + " wave " + state.wave + " tick " + state.tick);
        }
    }

    private static void installWake(Path run,int index,CoopSession session){
        Events.on(PlayerLeave.class,e -> nextRequest.remove(e.player.id));
        netServer.addPacketHandler(CoopSession.wake, (player,msg) -> {
            if(player==null || player.team()!=state.rules.defaultTeam || !player.isAdded()) return;
            int dest=Strings.parseInt(msg,-1);
            if(dest<=0 || dest>=session.ids.length || dest==index) return;
            long now=System.currentTimeMillis();
            if(now<nextRequest.getOrDefault(player.id,0L)) return;
            nextRequest.put(player.id,now+3000L);
            try{
                Files.createFile(run.resolve("requests").resolve(Integer.toString(dest)));
            }catch(FileAlreadyExistsException ignored){
                // Simultaneous trips to the same base share a single worker.
            }catch(IOException e){
                Log.warn("Cannot wake sector: @",e);
            }
        });
    }

    private static void broadcast(Path run, int index, CoopSession session){
        // Windows cannot replace a file while another sector has it open for reading.
        // Keep status updates separate from save I/O. A missed update expires after six seconds.
        try(var channel = FileChannel.open(run.resolve("roster.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock = channel.lock()){
            exchangeStatus(run, index, session);
        }catch(IOException error){
            Log.warn("Campaign status update skipped: @", error.getMessage());
        }
    }

    private static void exchangeStatus(Path run, int index, CoopSession session) throws IOException{
        var self = new Status();
        self.id = session.ids[index];
        self.wave = state.wave;
        self.online = true;
        self.paused = state.isPaused();
        self.lost = state.gameOver;
        self.captured = !self.lost && state.getSector().isCaptured();
        self.timestamp = System.currentTimeMillis();
        var names = new StringBuilder();
        for(Player player : Groups.player){
            if(names.length() >= 160){ names.append(" …"); break; }
            if(names.length() != 0) names.append(", ");
            names.append(player.plainName());
        }
        self.players = names.substring(0, Math.min(200, names.length()));
        if(session.planetMode()){
            Path dir=run.resolve("directory.json");
            var directory=JsonIO.read(Status[].class,Files.readString(dir));
            // Reserve enough time for a connection before an empty worker is allowed to stop.
            self.background=sleeping;
            if(index>0 && Groups.player.isEmpty() && self.timestamp-lastOccupied>15000L){
                Path lease=run.resolve(index+".lease");
                if(!Files.exists(lease) || self.timestamp-Long.parseLong(Files.readString(lease))>15000L)
                    self.background=true;
            }
            directory[index]=self;
            publish(dir,JsonIO.write(directory));
            if(!Groups.player.isEmpty()) Call.clientPacketReliable(roster,CoopBackground.encode(directory,self.timestamp));
            return;
        }
        publish(run.resolve(index + ".json"), JsonIO.write(self));
        if(Groups.player.isEmpty()) return;
        var states = new Status[session.ids.length];
        for(int i = 0; i < states.length; i++){
            var path = run.resolve(i + ".json");
            var value = Files.exists(path) ? JsonIO.read(Status.class, Files.readString(path)) : new Status();
            value.id = session.ids[i];
            value.online = self.timestamp - value.timestamp < 6000L;
            states[i] = value;
        }
        Call.clientPacketReliable(roster, JsonIO.write(states));
    }
}
