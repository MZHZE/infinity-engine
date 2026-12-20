package mindustry.coop;

import arc.Events;
import arc.Core;
import arc.struct.Seq;
import arc.util.Strings;
import mindustry.content.*;
import mindustry.core.NetClient;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.io.JsonIO;
import mindustry.type.Sector;
import mindustry.ui.dialogs.BaseDialog;
import mindustry.coop.CoopSession.Status;

import java.nio.file.*;
import java.util.Date;

import static mindustry.Vars.*;
import static mindustry.coop.CoopSession.*;

public final class CoopClient{
    private static String host;
    private static int index;
    private static Status[] worlds, byId;
    private static int pending=-1;
    private static long requested, retry;
    private static boolean planetMode;

    public static void install(){
        Events.on(StateChangeEvent.class, event -> {
            if(event.to == mindustry.core.GameState.State.menu){
                worlds = byId = null;
                pending = -1;
                host = null;
            }
        });
        Events.on(ClientServerConnectEvent.class, event -> {
            host = event.ip;
            index = event.port - CoopSession.port;
            pending=-1;
            planetMode=false;
            worlds = byId = null;
        });
        netClient.addPacketHandler(roster, message -> {
            if(!net.client() || !state.isCampaign() || state.getPlanet() != Planets.serpulo ||
                host == null || (index < 0 && !host.startsWith("steam:")) || index >= Planets.serpulo.sectors.size || message.length() > 26000) return;
            try{
                boolean all=message.startsWith("@");
                var next = all ? CoopBackground.decode(message) : JsonIO.read(Status[].class, message);
                if(next == null || next.length > (all?Planets.serpulo.sectors.size:maxWorlds) || next.length <= index) return;
                var seen = new Status[Planets.serpulo.sectors.size];
                for(Status s : next){
                    if(s == null || s.id < 0 || s.id >= seen.length || seen[s.id]!=null || s.players == null || s.players.length() > 300) return;
                    s.players = Strings.stripColors(s.players).replace("[", "").replace('\n', ' ');
                    seen[s.id] = s;
                }
                if(index < 0){
                    for(int i = 0; i < next.length; i++) if(next[i].id == state.getSector().id) index = i;
                }
                if(index < 0 || next[index].id != state.getSector().id) return;
                worlds=next;
                byId=seen;
                planetMode=all;
                checkTravel();
            }catch(RuntimeException ignored){
                // Ignore malformed extension packets from non-campaign servers.
            }
        });
    }

    public static void steamConnected(long lobby, int sectorIndex){
        host = "steam:" + lobby;
        index = sectorIndex;
        pending = -1;
        planetMode = false;
        worlds = byId = null;
    }

    public static boolean active(){
        return worlds != null && net.client() && state.isGame() && state.getSector() == sector(worlds[index].id);
    }

    public static boolean owner(){
        return active() && CoopHost.running() && "127.0.0.1".equals(host);
    }

    public static void research(TechTree.TechNode node){
        if(!owner() || node.content.unlockedHost()) return;
        if(state.isPaused()){
            ui.showInfoToast("Для исследования снимите общую паузу", 3f);
            return;
        }
        Call.serverPacketReliable(CoopSession.research, Integer.toString(TechTree.all.indexOf(node)));
    }

    public static Status status(Sector sector){
        if(!active() || sector == null || sector.planet != Planets.serpulo ||
            sector.id<0 || sector.id>=byId.length) return null;
        return byId[sector.id];
    }

    public static String title(Sector sector){
        return sector.preset == null ? "№ " + sector.id : sector.preset.localizedName;
    }

    public static String label(Sector sector){
        var s = status(sector);
        if(s == null) return "";
        String condition = !s.online ? "[gray]Нет связи" : s.lost ? "[scarlet]База потеряна" :
            s.captured ? "[lime]Захвачен" : "[accent]Волна " + s.wave;
        if(planetMode && s.online && !s.lost && s.players.isEmpty())
            condition = s.captured ? "[lightgray]Фон • производство" : "[orange]Фон • оборона на паузе";
        if(!planetMode && s.paused && !s.lost && s.online && s.players.isEmpty()) condition = "[orange]На паузе";
        if(s.online && !s.lost && state.isPaused() && !state.gameOver) condition = "[accent]Общая пауза";
        if(pending>=0 && pending<worlds.length && worlds[pending]==s) condition="[accent]Запуск сектора…";
        return title(sector) + "\n" + condition + "[]  " + (s.players.isEmpty() ? "—" : s.players);
    }

    public static void travel(Sector target){
        var s = status(target);
        if(s == null || !s.online || s.lost || target == state.getSector()) return;
        int dest = 0;
        while(worlds[dest] != s) dest++;
        if(planetMode && s.background){
            if(pending==dest){ pending=-1;ui.showInfoToast("Перелёт отменён",2f);return; }
            pending=dest;
            requested=System.currentTimeMillis();
            retry=requested+6000L;
            Call.serverPacketReliable(CoopSession.wake,Integer.toString(dest));
            ui.showInfoToast("Запуск базы. До готовности вы остаётесь здесь.",3f);
            return;
        }
        fly(dest);
    }

    private static void checkTravel(){
        if(pending<0) return;
        long now=System.currentTimeMillis();
        if(pending>=worlds.length || !worlds[pending].online || worlds[pending].lost || now-requested>90000L){
            pending=-1;
            ui.showInfoToast("Сектор недоступен. Вы остались на прежней базе.",4f);
        }else if(!worlds[pending].background && worlds[pending].online){
            fly(pending);
        }else if(now>=retry){
            retry=now+6000L;
            Call.serverPacketReliable(CoopSession.wake,Integer.toString(pending));
        }
    }

    private static void fly(int dest){
        pending=-1;
        ui.planet.hide();
        ui.paused.hide();
        worlds = byId = null;
        // Drop queued low-priority snapshots before NetClient clears the old world.
        net.setClientLoaded(false);
        if(host.startsWith("steam:") && CoopHost.lobby != null){
            CoopHost.lobby.travel(dest);
        }else{
            NetClient.connect(host, CoopSession.port + dest);
        }
    }

    public static void roster(arc.scene.ui.layout.Table table){
        table.top().right();
        if(!active()) return;
        if(worlds.length>6){
            table.pane(t -> rows(t)).width(360f).maxHeight(390f);
        }else rows(table);
    }

    private static void rows(arc.scene.ui.layout.Table table){
        for(var s : worlds){
            Sector target = sector(s.id);
            table.button("", mindustry.ui.Styles.flatt, () -> {
                ui.planet.lookAt(target);
                ui.planet.selectSector(target);
            }).width(330f).height(58f).padBottom(3f).update(b -> {
                b.setText(label(target));
                b.getLabel().setEllipsis(true);
                b.setChecked(target == state.getSector());
            }).row();
        }
    }

    public static void pauseKey(){
        if(owner()) CoopHost.togglePause();
        else ui.showInfoToast("Общей паузой управляет хост", 2f);
    }

    public static void controls(arc.scene.ui.layout.Table t, float width){
        if(!CoopHost.running()) return;
        t.button("", Icon.pause, CoopHost::togglePause).width(width).height(50f).padBottom(4f)
            .disabled(b -> CoopHost.changing())
            .update(b -> {
                boolean paused = CoopHost.paused();
                b.setText(paused ? "Продолжить кампанию" : "Пауза во всех секторах");
                for(var child : b.getChildren()){
                    if(child instanceof arc.scene.ui.Image image) image.setDrawable(paused ? Icon.play : Icon.pause);
                }
            }).row();
        if(CoopHost.steamHosting()){
            t.button("Пригласить через Steam", Icon.players, () -> CoopHost.lobby.invite()).width(width).height(50f).row();
        }
    }

    public static void show(){
        var dialog = new BaseDialog("Совместная кампания • Серпуло");
        dialog.addCloseButton();
        var body = new arc.scene.ui.layout.Table();
        dialog.cont.pane(body).width(545f).growY().with(p -> p.setScrollingDisabled(true, false));
        body.defaults().width(510f).pad(4f);
        body.table(t -> {
            t.add("@name").padRight(10f);
            t.field(Core.settings.getString("name"), text -> {
                player.name(text);
                Core.settings.put("name", text);
            }).growX().maxTextLength(maxNameLength);
        }).row();
        if(CoopHost.running()){
            body.add(CoopHost.planetMode() ? "Все базы доступны. Пустые секторы работают в фоне." : "Кампания открыта. Выберите сектор для входа.").wrap().row();
            controls(body, 510f);
            if(CoopHost.first() < 0) body.add("Сейчас нет доступных баз").row();
            for(int i = 0; i < (CoopHost.planetMode() ? 1 : CoopHost.count()); i++){
                int dest = CoopHost.planetMode() ? CoopHost.first() : i;
                if(dest < 0 || !CoopHost.available(dest)) continue;
                body.button(title(CoopHost.at(dest)), Icon.planet, () -> {
                    dialog.hide();
                    CoopHost.join(dest);
                }).height(48f).row();
            }
            body.button("Сохранить и остановить все секторы", Icon.save, () -> {
                dialog.hide();
                CoopHost.stop();
            }).height(55f).row();
        }else{
            int[] access = {steam && CoopHost.lobby != null ? 2 : 0};
            body.add("[lightgray]Без игроков оборона на паузе. На захваченных базах продолжается производство. Общую паузу включает хост через Esc.[]").wrap().row();
            body.table(t -> {
                String[] names = {"На этом ПК", "Локальная сеть", "Друзья Steam"};
                for(int i = 0; i < names.length; i++){
                    int mode = i;
                    t.button(names[i], mindustry.ui.Styles.togglet, () -> access[0] = mode)
                        .checked(b -> access[0] == mode).disabled(b -> mode == 2 && (!steam || CoopHost.lobby == null))
                        .growX().height(48f).pad(2f);
                }
            }).row();
            body.label(() -> access[0] == 2 ? "[accent]Приглашение друзей доступно в меню Esc" :
                access[0] == 1 ? "[accent]Подключение по IP хоста, порт " + CoopSession.port :
                steam ? "[gray]Только этот компьютер" : "[gray]Для приглашений запустите игру через Steam").wrap().row();
            if(Files.exists(CoopHost.folder().resolve("latest"))){
                body.table(t -> {
                    t.button("Продолжить", Icon.play, () -> launch(dialog, null, access[0])).height(52f).growX().padRight(4f);
                    t.button("Все сохранения", Icon.folder, () -> saves(dialog, access[0])).height(52f).growX();
                }).row();
            }
            int total=Planets.serpulo.sectors.count(Sector::hasBase);
            body.button("Все мои базы Серпуло • " + total,Icon.planet,()->{
                if(player.name.trim().isEmpty()){ui.showInfo("@noname");return;}
                try{
                    CoopHost.allBases(access[0] == 1, access[0] == 2);
                    dialog.hide();
                }catch(Exception e){ui.showException(e);}
            }).height(52f).growX().disabled(b -> total==0).row();
            body.button("Копия моих секторов", Icon.copy, () -> choose(dialog, access[0])).height(52f).row();
            body.button("Три высадки с нуля", Icon.planet, () -> launch(dialog, Seq.with(
                SectorPresets.nuclearComplex.sector, SectorPresets.saltFlats.sector, SectorPresets.frozenForest.sector), access[0])).height(52f).row();
            body.add("[lightgray]Три высадки создают новые базы с исследованиями хоста. Все изменения остаются в совместной кампании.[]").wrap().row();
        }
        dialog.show();
    }

    private static void saves(BaseDialog parent, int access){
        var dialog = new BaseDialog("Совместные кампании");
        dialog.addCloseButton();
        var paths = CoopHost.folder().toFile().listFiles(f -> f.isDirectory() && f.getName().matches("world-[0-9]+") &&
            Files.isRegularFile(f.toPath().resolve("started")));
        if(paths == null) return;
        java.util.Arrays.sort(paths, java.util.Comparator.comparingLong((java.io.File f) ->
            f.toPath().resolve("started").toFile().lastModified()).reversed());
        dialog.cont.pane(t -> {
            for(var file : paths){
                Path path = file.toPath();
                try{
                    var config = JsonIO.read(CoopSession.class, Files.readString(path.resolve("campaign.json")));
                    config.validate();
                    var names = new java.util.StringJoiner(" • ");
                    if(config.planetMode()) names.add("Все базы Серпуло • " + config.ids.length);
                    else for(int id : config.ids) names.add(title(sector(id)));
                    String date = String.format("%1$td.%1$tm.%1$tY   %1$tR", new Date(path.resolve("started").toFile().lastModified()));
                    t.button("[accent]" + date + "[]\n" + names, () -> {
                        if(player.name.trim().isEmpty()){
                            ui.showInfo("@noname");
                            return;
                        }
                        try{
                            dialog.hide();
                            parent.hide();
                            CoopHost.launch(null, access == 1, path, false, access == 2);
                        }catch(Exception e){
                            ui.showException(e);
                        }
                    }).width(500f).minHeight(70f).pad(4f).with(b -> b.getLabel().setWrap(true)).row();
                }catch(Exception error){
                    t.add("[scarlet]Не удалось прочитать " + file.getName()).row();
                }
            }
        }).maxHeight(400f);
        dialog.show();
    }

    private static void choose(BaseDialog parent, int access){
        var dialog = new BaseDialog("Выберите до " + maxWorlds + " секторов");
        dialog.addCloseButton();
        var selected = new Seq<Sector>();
        dialog.cont.pane(t -> {
            for(Sector s : Planets.serpulo.sectors){
                if(!s.hasBase() && (s.preset == null || !s.preset.unlocked() || s.isShielded())) continue;
                t.button(title(s) + (s.hasBase() ? "  [lime]База" : "  [accent]Высадка"), mindustry.ui.Styles.togglet, () -> {
                    if(!selected.remove(s) && selected.size < maxWorlds) selected.add(s);
                }).width(460f).height(48f).checked(b -> selected.contains(s)).row();
            }
        }).maxHeight(400f).row();
        dialog.buttons.button("Запустить", Icon.play, () -> {
            dialog.hide();
            launch(parent, selected, access);
        }).size(210f, 60f).disabled(b -> selected.isEmpty());
        dialog.show();
    }

    private static void launch(BaseDialog dialog, Seq<Sector> worlds, int access){
        if(player.name.trim().isEmpty()){
            ui.showInfo("@noname");
            return;
        }
        try{
            dialog.hide();
            CoopHost.launch(worlds, access == 1, null, false, access == 2);
        }catch(Exception e){
            ui.showException(e);
        }
    }
}
