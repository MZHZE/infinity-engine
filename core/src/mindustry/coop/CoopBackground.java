package mindustry.coop;

import mindustry.game.SectorInfo;
import mindustry.type.Sector;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

import static mindustry.Vars.*;
import static mindustry.coop.CoopSession.*;

/** Time advances only while the host is running. Sleeping sectors settle production lazily
 * from the same clock, without reading or mutating the original single-player save. */
final class CoopBackground{
    private final Path clock;
    private final Properties fractions = new Properties();
    private long accounted;

    CoopBackground(Path root, Path slot) throws IOException{
        clock = root.resolve("elapsed-ms");
        if(slot != null && Files.isRegularFile(slot.resolve("background"))){
            fractions.load(new StringReader(Files.readString(slot.resolve("background"))));
            accounted = Long.parseLong(fractions.getProperty("elapsed", "0"));
        }
    }

    static long now(Path root) throws IOException{
        Path clock = root.resolve("elapsed-ms");
        return Files.exists(clock) ? Long.parseLong(Files.readString(clock)) : 0L;
    }

    void save(Path slot) throws IOException{
        fractions.setProperty("elapsed", Long.toString(accounted));
        try(var writer = Files.newBufferedWriter(slot.resolve("background"))){
            fractions.store(writer, null);
        }
    }

    void update(boolean occupied) throws IOException{
        long now = Long.parseLong(Files.readString(clock));
        if(now <= accounted) return;
        long diff = now - accounted;
        accounted = now;
        if(occupied || state.gameOver || !state.isCampaign()) return;
        var here = state.getSector();
        var core = state.rules.defaultTeam.core();
        // Serpulo v160 freezes an attacked sector away from the player (Universe.runTurn).
        if(core == null || state.rules.waves || state.rules.attackMode) return;
        settle(here.info, core, diff);
        state.tick += diff * 0.06;
    }

    void settle(SectorInfo info, CoreBuild core, long millis){
        if(millis <= 0 || info.waves || info.attack || !info.hasCore) return;
        info.minutesCaptured += millis / 60000f;
        info.production.each((item, rate) -> {
            if(!Float.isFinite(rate.mean) || rate.mean == 0f) return;
            String name = "item." + item.name;
            double change = rate.mean * (millis / 1000d) + Double.parseDouble(fractions.getProperty(name, "0"));
            double whole = change < 0 ? Math.ceil(change) : Math.floor(change);
            int old = core.items.get(item);
            int amount = (int)Math.max(0, Math.min(core.storageCapacity, old + whole));
            core.items.set(item, amount);
            if((change > 0 && amount == core.storageCapacity) || (change < 0 && amount == 0)){
                fractions.remove(name);
            }else{
                fractions.setProperty(name, Double.toString(change - whole));
            }
        });
    }

    static Status[] initial(Path root, int[] ids) throws IOException{
        Status[] list = new Status[ids.length];
        for(int i=0;i<ids.length;i++){
            Path dir = root.resolve(Integer.toString(ids[i]));
            Path slot = current(dir);
            if(slot == null) throw new IOException("Missing base " + ids[i]);
            var info = mindustry.io.JsonIO.read(SectorInfo.class, Files.readString(slot.resolve("sector.json")));
            var row = list[i] = new Status();
            row.id=ids[i];
            row.lost=!info.hasCore;
            row.captured=info.hasCore && !info.waves && !info.attack;
            row.wave=info.wave;
            row.background=true;
            row.online=true;
        }
        // Keep the entry port stable even after the original starting base was lost.
        int first = 0;
        while(first < list.length && list[first].lost) first++;
        if(first == list.length) throw new IOException("Все базы потеряны");
        Status tmp = list[0];
        list[0] = list[first];
        list[first] = tmp;
        ids[0] = list[0].id;
        ids[first] = list[first].id;
        return list;
    }

    static Path current(Path dir) throws IOException{
        Path pointer=dir.resolve("current");
        if(!Files.exists(pointer)) return null;
        String slot=Files.readString(pointer);
        if(!slot.equals("a") && !slot.equals("b")) throw new IOException("Invalid checkpoint");
        return dir.resolve(slot);
    }

    // One bounded packet for the whole planet. Idle entries do not need time stamps or names.
    static String encode(Status[] list, long now){
        StringBuilder text=new StringBuilder("@");
        // All sector rows plus UTF-8 player names must fit the 16 KiB Steam/Arc packet buffer.
        int left=3200;
        for(var s:list){
            boolean idle=s.background || now-s.timestamp>6000;
            text.append(s.id).append(',').append(s.wave).append(',').append(
                (idle?1:0) | (s.captured?2:0) | (s.lost?4:0) | (s.online?0:8) | (s.paused?16:0)).append(',');
            if(!idle && left>0){
                String name=s.players.replace('\n',' ').replace('\r',' ');
                if(name.length()>240) name=name.substring(0,240);
                int bytes=name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if(bytes<=left){text.append(name);left-=bytes;}
            }
            text.append('\n');
        }
        return text.toString();
    }

    static Status[] decode(String packet){
        String[] rows=packet.substring(1).split("\n");
        if(rows.length==0 || rows.length>mindustry.content.Planets.serpulo.sectors.size) return null;
        var list=new Status[rows.length];
        for(int i=0;i<rows.length;i++){
            String[] fields=rows[i].split(",",4);
            if(fields.length!=4) return null;
            Status s=list[i]=new Status();
            s.id=Integer.parseInt(fields[0]);
            s.wave=Integer.parseInt(fields[1]);
            int flags=Integer.parseInt(fields[2]);
            s.paused=(flags&16)!=0;
            s.background=(flags&1)!=0;
            s.captured=(flags&2)!=0;
            s.lost=(flags&4)!=0;
            s.online=(flags&8)==0;
            s.players=fields[3];
        }
        return list;
    }
}
