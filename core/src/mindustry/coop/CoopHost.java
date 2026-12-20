package mindustry.coop;

import arc.Core;
import arc.struct.Seq;
import mindustry.content.Planets;
import mindustry.io.JsonIO;
import mindustry.type.Sector;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static mindustry.Vars.*;
import static mindustry.coop.CoopSession.*;

/** The desktop client owns the lifetime of the worlds, including while it is travelling. */
public final class CoopHost{
    private static volatile CoopHost instance;
    private final List<Process> children = new ArrayList<>();
    private final Path root, run;
    private final CoopSession session;
    private volatile boolean closing;
    private final Map<Integer, Process> awake = new HashMap<>();
    private final Set<Integer> failed = new HashSet<>();
    private String javaPath, enginePath;
    private long renewAt, clockOrigin, previousTime, lastPublish, pausedAt;
    private volatile boolean paused, changing;
    private volatile int entry;
    public interface Lobby{
        void open();
        void close();
        void travel(int index);
        void invite();
    }
    public static Lobby lobby;

    public static boolean steamHosting(){
        var h = instance;
        return h != null && !h.closing && h.session.viaSteam;
    }

    public static boolean canRoute(int index){
        return steamHosting() && available(index);
    }

    static boolean available(int index){
        var h = instance;
        return h != null && !h.closing && index >= 0 && index < h.session.ids.length
            && Files.exists(h.run.resolve(index + ".ready")) && !Files.exists(h.run.resolve(index + ".lost"));
    }

    public static int first(){
        var h = instance;
        if(h == null) return -1;
        if(available(h.entry)) return h.entry;
        for(int i = 0; i < h.session.ids.length; i++) if(available(i)) return i;
        return -1;
    }

    static boolean paused(){ return instance != null && instance.paused; }
    static boolean changing(){ return instance == null || instance.changing || instance.closing; }

    static void togglePause(){
        var h = instance;
        if(h == null || changing()) return;
        h.changing = true;
        arc.util.Threads.daemon("Pause campaign", () -> {
            try{
                h.setPaused(!h.paused);
            }catch(IOException error){
                Core.app.post(() -> ui.showException(error));
            }finally{
                h.changing = false;
            }
        });
    }

    private long elapsed(){
        return TimeUnit.NANOSECONDS.toMillis((paused ? pausedAt : System.nanoTime()) - clockOrigin);
    }

    private synchronized void setPaused(boolean value) throws IOException{
        if(closing || paused == value || clockOrigin == 0L) return;
        var flag = run.resolve("paused");
        if(value){
            long now = System.nanoTime();
            if(session.planetMode()){
                lastPublish = TimeUnit.NANOSECONDS.toMillis(now - clockOrigin);
                publish(root.resolve("elapsed-ms"), Long.toString(previousTime + lastPublish));
            }
            Files.createFile(flag);
            pausedAt = now;
        }else{
            Files.deleteIfExists(flag);
            clockOrigin += System.nanoTime() - pausedAt;
        }
        paused = value;
    }

    static boolean planetMode(){return instance!=null && instance.session.planetMode();}
    private Thread shutdown;
    private FileChannel channel;
    private FileLock lock;

    private CoopHost(Path path, CoopSession config) throws IOException{
        root = path;
        run = Files.createTempDirectory(root, "run-");
        session = config;
    }

    static Path folder(){
        return dataDirectory.child("coop-serpulo").file().toPath().toAbsolutePath();
    }

    static int count(){
        return instance.session.ids.length;
    }

    static Sector at(int index){
        return sector(instance.session.ids[index]);
    }

    static boolean running(){
        return instance != null;
    }

    static Path latest() throws IOException{
        var dir = folder();
        if(!Files.isRegularFile(dir.resolve("latest"))) return null;
        String name = Files.readString(dir.resolve("latest"));
        if(!name.matches("world-[0-9]+")) throw new IOException("Invalid campaign name");
        return dir.resolve(name);
    }

    static String[] activeMods(){
        var paths = new ArrayList<String>();
        for(var mod : mods.list()){
            if(mod.enabled()) paths.add(mod.file.file().getAbsolutePath());
        }
        paths.sort(String::compareTo);
        return paths.toArray(new String[0]);
    }

    static void launch(Seq<Sector> selected, boolean lan) throws IOException{
        launch(selected, lan, null);
    }

    static void launch(Seq<Sector> selected, boolean lan, Path saved) throws IOException{
        launch(selected, lan, saved, false, false);
    }

    static void allBases(boolean lan, boolean viaSteam) throws IOException{
        Seq<Sector> owned=Planets.serpulo.sectors.select(Sector::hasBase);
        if(owned.isEmpty()) throw new IOException("На Серпуло пока нет баз");
        launch(owned, lan, null, true, viaSteam);
    }

    static void launch(Seq<Sector> selected, boolean lan, Path saved, boolean planet, boolean viaSteam) throws IOException{
        if(viaSteam && (lan || !steam || lobby == null)) throw new IOException("Steam недоступен");
        if(running() || net.active() || !state.isMenu()) throw new IOException("Сначала выйдите в меню");
        Files.createDirectories(folder());
        Path root;
        CoopSession config;
        if(selected == null){
            root = saved == null ? latest() : saved;
            if(root == null) throw new IOException("Нет сохранения");
            config = JsonIO.read(CoopSession.class, Files.readString(root.resolve("campaign.json")));
            config.validate();
            for(int id : config.ids){
                if(!Files.isRegularFile(root.resolve(id + "/current"))) throw new IOException("Нет сохранения сектора " + id);
            }
            if(!Arrays.equals(config.mods, activeMods())) throw new IOException("Верните исходный набор модов");
        }else{
            config = new CoopSession();
            config.format = planet ? planetFormat : version;
            config.ids = new int[selected.size];
            for(int i = 0; i < selected.size; i++) config.ids[i] = selected.get(i).id;
            config.validate();
            config.mods = activeMods();
            root = Files.createTempDirectory(folder(), "world-");
            for(var sector : selected){
                if(sector.hasBase()) checkpoint(root.resolve("" + sector.id), sector, true);
            }
            CoopProgress.seed(root);
            publish(root.resolve("rules.json"), JsonIO.write(Planets.serpulo.campaignRules));
        }
        config.lan = lan;
        config.viaSteam = viaSteam;
        var host = new CoopHost(root, config);
        if(config.planetMode()){
            Files.createDirectories(host.run.resolve("requests"));
            var list=CoopBackground.initial(root,config.ids);
            publish(host.run.resolve("directory.json"),JsonIO.write(list));
        }
        // Choose access separately for every launch. The worker only reads the local runtime config.
        publish(host.run.resolve("session.json"), JsonIO.write(config));
        if(selected != null) publish(root.resolve("campaign.json"), JsonIO.write(config));
        instance = host;
        ui.loadfrag.show("Запуск секторов…");
        var thread = new Thread(host::start, "Infinity campaign");
        thread.setDaemon(true);
        thread.start();
    }

    private void start(){
        try{
            channel = FileChannel.open(root.resolve("host.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = channel.tryLock();
            if(lock == null) throw new IOException("Кампания уже запущена");
            shutdown = new Thread(this::finish, "Save co-op campaign");
            Runtime.getRuntime().addShutdownHook(shutdown);
            String join = File.pathSeparator;
            String classpath = String.join(join, Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(join)))
                .map(p -> Path.of(p).toAbsolutePath().toString()).toArray(String[]::new));
            // Native desktop launchers may supply an empty or relative application classpath.
            var source = CoopWorker.class.getProtectionDomain().getCodeSource();
            if(source != null && "file".equals(source.getLocation().getProtocol())){
                Path engine = Path.of(source.getLocation().toURI());
                if(Files.isRegularFile(engine)) classpath = engine.toString();
            }
            javaPath=Path.of(System.getProperty("java.home"),"bin","java").toString();
            enginePath=classpath;
            if(session.planetMode()){
                previousTime=CoopBackground.now(root);
                publish(root.resolve("elapsed-ms"),Long.toString(previousTime));
                spawn(0);
            }else{
                for(int i=0;i<session.ids.length;i++) spawn(i);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
            int entry = -1;
            for(int i = 0; i < children.size(); i++){
                while(!Files.exists(run.resolve(i + ".ready"))){
                    if(closing) return;
                    if(!children.get(i).isAlive() || System.nanoTime() > deadline){
                        throw new IOException("Не удалось запустить сектор " + session.ids[i] + "\n" + run);
                    }
                    Thread.sleep(100);
                }
                if(entry < 0 && !Files.exists(run.resolve(i + ".lost"))) entry = i;
            }
            if(entry < 0) throw new IOException("Все базы потеряны");
            publish(root.resolve("started"), Long.toString(System.currentTimeMillis()));
            publish(folder().resolve("latest"), root.getFileName().toString());
            clockOrigin=System.nanoTime();
            publish(run.resolve("play"), "start");
            this.entry = entry;
            int first = entry;
            Core.app.post(() -> {
                if(closing) return;
                ui.loadfrag.hide();
                if(session.viaSteam) lobby.open();
                join(first);
            });
            while(!closing){
                if(session.planetMode()){
                    maintain();
                    Thread.sleep(250);
                    continue;
                }
                for(int i = 0; i < children.size(); i++){
                    if(!children.get(i).isAlive() && !closing) throw new IOException("Сектор " + session.ids[i] + " остановлен. Журнал в " + run.resolve(i + "/server.log"));
                }
                Thread.sleep(1000);
            }
        }catch(Exception e){
            finish();
            Core.app.post(() -> {
                ui.loadfrag.hide();
                ui.showException(e);
            });
        }
    }

    private synchronized void spawn(int index) throws IOException{
        if(closing || awake.containsKey(index)) return;
        Files.deleteIfExists(run.resolve(index + ".ready"));
        Path cwd=session.planetMode() ? Files.createTempDirectory(run,index+"-") : Files.createDirectory(run.resolve(""+index));
        var builder=new ProcessBuilder(javaPath,"-Xmx768m","-XX:ActiveProcessorCount=2",
            "-Dmindustry.data.dir="+cwd.resolve("data"),"-cp",enginePath,
            CoopWorker.class.getName(),run.toString(),Integer.toString(index));
        builder.directory(cwd.toFile()).redirectErrorStream(true).redirectOutput(cwd.resolve("server.log").toFile());
        Process process=builder.start();
        children.add(process);
        awake.put(index,process);
    }

    private synchronized void maintain() throws IOException{
        if(closing) return;
        long elapsed=elapsed();
        if(elapsed-lastPublish>=1000){
            publish(root.resolve("elapsed-ms"),Long.toString(previousTime+elapsed));
            lastPublish=elapsed;
        }
        for(var it=awake.entrySet().iterator();it.hasNext();){
            var pair=it.next();
            Process proc=pair.getValue();
            if(proc.isAlive()) continue;
            if(pair.getKey()==0)
                throw new IOException("Остановился входной сектор " + session.ids[0] + ". Журналы в " + run);
            if(proc.exitValue()!=0) markFailed(pair.getKey());
            Files.deleteIfExists(run.resolve(pair.getKey() + ".ready"));
            children.remove(proc);
            it.remove();
        }
        // Keep a live entry for invitations after a defeat, even if every other base was asleep.
        if(entry >= 0 && (failed.contains(entry) || Files.exists(run.resolve(entry + ".lost")))){
            var list = JsonIO.read(Status[].class, Files.readString(run.resolve("directory.json")));
            int next = -1;
            for(int i=0; i<list.length; i++){
                if(i != entry && !list[i].lost && list[i].online && !failed.contains(i) &&
                    !Files.exists(run.resolve(i + ".lost"))){
                    next = i;
                    if(awake.containsKey(i)) break;
                }
            }
            entry = next;
            if(next >= 0) spawn(next);
        }
        if(entry > 0 && System.nanoTime() > renewAt){
            publish(run.resolve(entry + ".lease"), Long.toString(System.currentTimeMillis()));
            renewAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        }
        try(var requests=Files.newDirectoryStream(run.resolve("requests"))){
            for(var request: requests){
                String name=request.getFileName().toString();
                if(!name.matches("[0-9]{1,5}")) continue;
                int index=Integer.parseInt(name);
                if(index>0 && index<session.ids.length && !failed.contains(index)){
                    try{
                        if(!awake.containsKey(index)) spawn(index);
                        publish(run.resolve(index+".lease"),Long.toString(System.currentTimeMillis()));
                    }catch(IOException e){
                        if(!awake.containsKey(index)) markFailed(index);
                        else arc.util.Log.warn("Cannot extend sector lease: @", e);
                    }
                }
                Files.deleteIfExists(request);
            }
        }
    }

    // A broken secondary save must not close all other worlds or disconnect their players.
    private void markFailed(int index) throws IOException{
        failed.add(index);
        try(var ch=FileChannel.open(run.resolve("roster.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var held=ch.lock()){
            var file=run.resolve("directory.json");
            var list=JsonIO.read(Status[].class, Files.readString(file));
            list[index].online=false;
            list[index].background=true;
            list[index].players="";
            publish(file, JsonIO.write(list));
        }
        Core.app.post(() -> ui.showInfoToast("Сектор " + session.ids[index] + " недоступен. Журналы в " + run, 6f));
    }

    static void join(int index){
        ui.join.connect("127.0.0.1", CoopSession.port + index);
    }

    static void stop(){
        var host = instance;
        if(host == null) return;
        if(host.session.viaSteam) lobby.close();
        ui.loadfrag.show("Сохранение секторов…");
        new Thread(() -> {
            boolean ok = host.finish();
            Core.app.post(() -> {
                ui.loadfrag.hide();
                if(!ok) ui.showInfo("Сохранение завершилось с ошибкой. Проверьте журналы в " + host.run);
            });
        }, "Stop co-op campaign").start();
    }

    private synchronized boolean finish(){
        if(closing) return true;
        closing = true;
        if(session.viaSteam) Core.app.post(lobby::close);
        boolean ok = true;
        if(session.planetMode() && clockOrigin!=0L){
            try{publish(root.resolve("elapsed-ms"), Long.toString(previousTime+elapsed()));}
            catch(IOException e){ok=false;}
        }
        for(var child : children){
            try{ child.getOutputStream().close(); }catch(IOException ignored){}
        }
        for(var child : children){
            try{
                if(!child.waitFor(20, TimeUnit.SECONDS) || child.exitValue() != 0) ok = false;
            }catch(InterruptedException e){
                Thread.currentThread().interrupt();
                ok = false;
            }
        }
        try{
            if(lock != null) lock.release();
            if(channel != null) channel.close();
        }catch(IOException e){ ok = false; }
        try{
            if(shutdown != null) Runtime.getRuntime().removeShutdownHook(shutdown);
        }catch(IllegalStateException ignored){}
        instance = null;
        return ok;
    }
}
