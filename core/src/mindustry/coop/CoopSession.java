package mindustry.coop;

import arc.files.Fi;
import mindustry.content.Planets;
import mindustry.game.SectorInfo;
import mindustry.io.*;
import mindustry.type.Sector;

import java.io.IOException;
import java.nio.file.*;

import static java.nio.file.StandardCopyOption.*;

/** On-disk format of an independent, host-owned Serpulo campaign. */
public class CoopSession{
    public static final int version = 3, port = 7567, maxWorlds = 6;
    public static final String roster = "infinity-sectors-3", research = "infinity-research-3";

    public static final int planetFormat = 4;
    public static final String wake = "infinity-wake-4";
    public boolean planetMode(){return format == planetFormat;}

    public int format;
    public int[] ids;
    public String[] mods;
    public boolean lan;
    public boolean viaSteam;
    public static final String steamProtocol = "serpulo-1";

    public static class Status{
        public int id, wave;
        public boolean online, captured, lost, background, paused;
        public String players = "";
        public long timestamp;
    }

    public static Sector sector(int id){
        return Planets.serpulo.sectors.get(id);
    }

    public void validate() throws IOException{
        if((format != version && !planetMode()) || ids == null || ids.length == 0 || ids.length > (planetMode() ? Planets.serpulo.sectors.size : maxWorlds)) throw new IOException("Invalid campaign");
        var seen = new java.util.HashSet<Integer>();
        for(int id : ids){
            if(id < 0 || id >= Planets.serpulo.sectors.size || !seen.add(id)) throw new IOException("Invalid sector " + id);
        }
    }

    static void publish(Path path, String data) throws IOException{
        Path next = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(next, data);
        for(int attempt = 0; ; attempt++){
            try{
                Files.move(next, path, ATOMIC_MOVE, REPLACE_EXISTING);
                return;
            }catch(AccessDeniedException busy){
                if(attempt >= 4) throw busy;
                java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L << attempt);
            }
        }
    }

    static Fi file(Path path){
        return new Fi(path.toFile());
    }

    // Only expose a checkpoint once both the map and its campaign metadata are complete.
    static void checkpoint(Path dir, Sector sector, boolean copy) throws IOException{
        Path pointer = dir.resolve("current");
        String slot = Files.exists(pointer) && "a".equals(Files.readString(pointer)) ? "b" : "a";
        Path next = Files.createDirectories(dir.resolve(slot));
        Path map = next.resolve("world.msav");
        if(copy){
            Files.copy(sector.save.file.file().toPath(), map);
        }else{
            SaveIO.write(file(map));
        }
        Files.writeString(next.resolve("sector.json"), JsonIO.write(sector.info));
        if(!copy && CoopWorker.background != null) CoopWorker.background.save(next);
        publish(pointer, slot);
    }

    static boolean restore(Path dir, Sector sector) throws IOException{
        Path pointer = dir.resolve("current");
        if(!Files.exists(pointer)) return false;
        String slot = Files.readString(pointer);
        if(!slot.equals("a") && !slot.equals("b")) throw new IOException("Invalid checkpoint");
        Path source = dir.resolve(slot);
        sector.info = JsonIO.read(SectorInfo.class, Files.readString(source.resolve("sector.json")));
        // Do not fall back to a map from another checkpoint with this slot's metadata.
        SaveIO.load(SaveIO.getStream(file(source.resolve("world.msav"))), mindustry.Vars.world.context);
        if(mindustry.Vars.state.getSector() != sector) throw new IOException("Sector mismatch");
        return true;
    }
}
