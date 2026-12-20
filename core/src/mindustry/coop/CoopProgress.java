package mindustry.coop;

import arc.Events;
import arc.util.Strings;
import mindustry.content.*;
import mindustry.content.TechTree.TechNode;
import mindustry.ctype.*;
import mindustry.game.EventType.*;
import mindustry.gen.Player;
import mindustry.type.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Properties;

import static mindustry.Vars.*;

/** Shared research is serialized by the host machine. No client-supplied costs or unlocks. */
final class CoopProgress{
    private final Path root;
    private final Properties pending = new Properties();
    private String previous, lastRead;

    CoopProgress(Path root){
        this.root = root;
    }

    private static String key(UnlockableContent c){
        return c.getContentType().name() + "." + c.name;
    }

    private static String key(TechNode node, Item item){
        return "req." + key(node.content) + "." + item.name;
    }

    static void seed(Path root) throws IOException{
        var data = new Properties();
        for(ContentType type : ContentType.all){
            for(Content c : content.getBy(type)){
                if(c instanceof UnlockableContent u && u.unlocked()) data.setProperty(key(u), "1");
            }
        }
        for(var node : TechTree.all){
            for(var stack : node.finishedRequirements){
                if(stack.amount > 0) data.setProperty(key(node, stack.item), "" + stack.amount);
            }
        }
        for(var sector : Planets.serpulo.sectors){
            if(sector.hasBase()) data.setProperty("base." + sector.id, sector.isCaptured() ? "captured" : "active");
        }
        write(root, data);
    }

    private static void write(Path root, Properties data) throws IOException{
        var text = new StringWriter();
        data.store(text, null);
        CoopSession.publish(root.resolve("progress.properties"), text.toString());
    }

    void install(){
        Events.on(UnlockEvent.class, event -> pending.setProperty(key(event.content), "1"));
        netServer.addPacketHandler(CoopSession.research, (player, message) -> {
            if(player == null || player.con == null || !player.isAdded() || state.isPaused() || player.team() != state.rules.defaultTeam || state.gameOver || !"127.0.0.1".equals(player.con.address)) return;
            int index = Strings.parseInt(message, -1);
            if(index < 0 || index >= TechTree.all.size) return;
            try{
                sync(player, TechTree.all.get(index));
            }catch(IOException e){
                throw new UncheckedIOException(e);
            }
        });
    }

    void sync(Player player, TechNode request) throws IOException{
        try(var channel = FileChannel.open(root.resolve("progress.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock = channel.lock()){
            String text = Files.readString(root.resolve("progress.properties"));
            boolean playing = state.isCampaign() && state.isGame();
            if(playing){
                String mark = state.gameOver ? "lost" : state.getSector().isCaptured() ? "captured" : "active";
                if(!mark.equals(previous)){
                    pending.setProperty("base." + state.getSector().id, mark);
                    previous = mark;
                }
            }
            if(request == null && pending.isEmpty() && text.equals(lastRead)) return;
            var data = new Properties();
            data.load(new StringReader(text));
            if(!text.equals(lastRead)){
                for(ContentType type : ContentType.all){
                    for(Content c : content.getBy(type)){
                        if(c instanceof UnlockableContent u && data.containsKey(key(u)) && !u.unlocked()){
                            if(playing) u.unlock();
                            else u.quietUnlock();
                        }
                    }
                }
                for(var node : TechTree.all){
                    for(var stack : node.finishedRequirements){
                        stack.amount = Integer.parseInt(data.getProperty(key(node, stack.item), "0"));
                    }
                }
                for(var sector : Planets.serpulo.sectors){
                    String mark = data.getProperty("base." + sector.id);
                    CoopWorker.bases[sector.id] = "active".equals(mark) || "captured".equals(mark);
                    CoopWorker.captured[sector.id] = "captured".equals(mark);
                }
                lastRead = text;
            }
            if(request != null) spend(player, request);
            if(playing){
                // Control normally checks zero-cost nodes on desktop. Workers have no Control instance.
                for(var node : TechTree.all){
                    if(!node.content.unlocked() && (node.parent == null || node.parent.content.unlocked()) &&
                        node.requirements.length == 0 && !node.objectives.contains(o -> !o.complete())){
                        node.content.unlock();
                    }
                }
            }
            if(!pending.isEmpty()){
                boolean changed = false;
                for(var entry : pending.entrySet()){
                    if(!entry.getValue().equals(data.put(entry.getKey(), entry.getValue()))) changed = true;
                }
                if(changed) write(root, data);
                pending.clear();
            }
        }
    }

    private void spend(Player player, TechNode node) throws IOException{
        if(node.content.unlocked() || node.parent == null || !node.parent.content.unlocked() ||
            node.rootNode != Planets.serpulo.techTree || node.objectives.contains(obj -> !obj.complete())){
            player.sendMessage("[accent]Исследование пока недоступно.");
            return;
        }

        boolean complete = true, changed = false;
        var items = state.rules.defaultTeam.items();
        var report = new StringBuilder();
        for(int i = 0; i < node.requirements.length; i++){
            var cost = node.requirements[i];
            var paid = node.finishedRequirements[i];
            int amount = Math.max(0, Math.min(cost.amount - paid.amount, items.get(cost.item)));
            if(amount > 0){
                items.remove(cost.item, amount);
                paid.amount += amount;
                pending.setProperty(key(node, cost.item), "" + paid.amount);
                changed = true;
            }
            if(paid.amount < cost.amount){
                complete = false;
                report.append(" ").append(cost.item.emoji()).append(paid.amount).append("/").append(cost.amount);
            }
        }
        if(changed) CoopSession.checkpoint(root.resolve("" + state.getSector().id), state.getSector(), false);
        if(complete){
            node.content.unlock();
            Events.fire(new ResearchEvent(node.content));
        }
        node.save();
        if(!complete) player.sendMessage("[accent]Вложено[]" + report);
    }
}
