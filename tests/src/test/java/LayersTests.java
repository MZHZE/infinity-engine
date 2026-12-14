import arc.files.*;
import arc.func.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.core.GameState.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.io.*;
import mindustry.world.*;
import mindustry.world.blocks.power.PowerGenerator.*;
import mindustry.world.meta.*;
import org.junit.jupiter.api.*;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

/** INF: подземный ярус (mindustry.world.Layers) — проверки без окна на карте groundZero. */
public class LayersTests{
    static final Fi saves = new Fi("../../tests/build/test_data/layers");

    @BeforeAll
    static void launch(){
        ApplicationTests.launchApplication(false);
    }

    @BeforeEach
    void reset(){
        Time.setDeltaProvider(() -> 1f);
        logic.reset();
        state.set(State.menu);
    }

    /** Как «Своя игра» с галочкой «Подземный ярус»: правила передаются в loadMap и ставятся после загрузки. */
    int loadWithSubsoil(){
        Rules rules = new Rules();
        rules.subsoil = true;
        world.loadMap(ApplicationTests.testMap, rules);
        state.rules = rules;
        state.set(State.playing);
        return ApplicationTests.testMap.width;
    }

    @Test
    void noSubsoilByDefault(){
        world.loadMap(ApplicationTests.testMap);
        assertFalse(Layers.enabled());
        assertEquals(ApplicationTests.testMap.width, world.width());
    }

    /** Этап 3 (10.12.2026): подземка — порода с пещерами, озёрами, тёплыми карманами и жилами, в том числе под породой. */
    @Test
    void subsoilIsGenerated(){
        Layers.genSeed = 4242;
        int w = loadWithSubsoil();
        int h = world.height(), total = 0, open = 0, oresUnderRock = 0, warm = 0, wet = 0, slag = 0;
        for(int x = Layers.offset + 1; x < Layers.offset + w - 1; x++){
            for(int y = 1; y < h - 1; y++){
                Tile t = world.tile(x, y);
                total++;
                if(t.block() == Blocks.air) open++;
                if(t.overlay() != Blocks.air && t.block() == Blocks.stoneWall) oresUnderRock++;
                if(t.floor() == Blocks.hotrock || t.floor() == Blocks.magmarock) warm++;
                if(t.floor() == Blocks.water || t.floor() == Blocks.deepwater) wet++;
                if(t.floor() == Blocks.slag) slag++;
            }
        }
        float share = open / (float)total;
        String info = "открыто " + (int)(share * 100) + "%, жил под породой " + oresUnderRock + ", тёплых " + warm + ", воды " + wet + ", шлака " + slag;
        assertTrue(share > 0.05f && share < 0.4f, info);
        assertTrue(oresUnderRock > 30, info);
        assertTrue(warm > 0, info);
        assertTrue(wet + slag > 0, info);
        //край яруса — сплошная порода, комната — открытый камень
        assertSame(Blocks.stoneWall, world.tile(Layers.offset, h / 2).block());
        assertSame(Blocks.stone, world.tile(Layers.offset + w / 2, h / 2).floor());
        System.out.println("[subsoilIsGenerated] " + info);
    }

    /**
     * 10.12.2026: при широком кадре (посадка ядра, сильное отдаление) камера остаётся на месте — раньше её сдвигало
     * вбок, чтобы в кадр не попал другой ярус; теперь чужой ярус закрывает маска. Центр камеры за свой ярус не уходит.
     */
    @Test
    void wideCameraStaysInPlace(){
        int w = loadWithSubsoil();
        arc.graphics.Camera cam = new arc.graphics.Camera();
        cam.height = 400f;

        //кадр втрое шире яруса, камера у правого края поверхности — как при посадке ядра у края карты
        cam.width = w * 3f * tilesize;
        float cx = (w - 5) * tilesize;
        cam.position.set(cx, 200f);
        Layers.clampCamera(cam);
        assertEquals(cx, cam.position.x, 0.01f, "камера при широком кадре не должна уезжать");

        //узкий кадр, центр забрёл в полосу — возвращается к краю своего яруса (запас — четверть кадра)
        cam.width = 80f;
        cam.position.x = Layers.right(0) + Layers.gap * tilesize * 0.4f;
        Layers.clampCamera(cam);
        assertEquals(Layers.right(0) + 20f, cam.position.x, 0.01f);
        assertEquals(0, Layers.layerOfWorld(cam.position.x));

        //то же под землёй: центр не уходит левее своего яруса
        cam.position.x = Layers.left(1) - Layers.gap * tilesize * 0.4f;
        Layers.clampCamera(cam);
        assertEquals(Layers.left(1) - 20f, cam.position.x, 0.01f);
        assertEquals(1, Layers.layerOfWorld(cam.position.x));
    }

    @Test
    void mapGetsSubsoil(){
        int w = loadWithSubsoil();
        int h = world.height();

        assertTrue(Layers.enabled());
        assertEquals(w, Layers.width);
        assertEquals(Layers.defaultGap, Layers.gap);
        assertEquals(w * 2 + Layers.defaultGap, world.width());

        //поверхность на месте: ядро там же, где было
        Building core = state.teams.playerCores().first();
        assertTrue(core.tile.x < w, "ядро должно остаться на поверхности");

        assertSame(Blocks.subsoilGap, world.tile(w, 0).block());
        assertSame(Blocks.subsoilGap, world.tile(Layers.offset - 1, h - 1).block());
        assertSame(Blocks.stoneWall, world.tile(Layers.offset, 0).block());

        Tile center = world.tile(Layers.offset + w / 2, h / 2);
        assertSame(Blocks.air, center.block(), "в центре подземки должна быть комната");
        assertSame(Blocks.stone, center.floor());

        //под точкой поверхности — та же точка подземки, и обратно
        Tile top = world.tile(3, 5);
        Tile low = Layers.below(top);
        assertEquals(3 + Layers.offset, low.x);
        assertEquals(5, low.y);
        assertSame(top, Layers.above(low));
        assertEquals(3, Layers.localX(low.x));
        assertEquals(1, Layers.layerOf(low.x));
        assertEquals(0, Layers.layerOf(top.x));
    }

    @Test
    void conveyorWorksBelow(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;
        int x0 = Layers.offset + w / 2 - 4;

        world.tile(x0, y).setBlock(Blocks.itemSource, Team.sharded);
        world.tile(x0, y).build.configureAny(Items.copper);
        for(int i = 1; i <= 5; i++){
            world.tile(x0 + i, y).setBlock(Blocks.conveyor, Team.sharded, 0);
        }
        world.tile(x0 + 6, y).setBlock(Blocks.container, Team.sharded);
        Building box = world.tile(x0 + 6, y).build;

        for(Tile tile : world.tiles){
            if(tile.build != null && tile.isCenter()) tile.build.updateProximity();
        }
        for(int i = 0; i < 600; i++){
            Time.update();
            for(Tile tile : world.tiles){
                if(tile.build != null && tile.isCenter()) tile.build.update();
            }
        }

        assertTrue(box.items.get(Items.copper) > 0, "медь должна доехать по конвейеру внизу");
    }

    @Test
    void flyersStayInTheirLayer(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;

        Unit top = UnitTypes.flare.spawn(Team.sharded, (w - 2) * tilesize, y * tilesize);
        Unit low = UnitTypes.flare.spawn(Team.sharded, (Layers.offset + 1) * tilesize, y * tilesize);

        for(int i = 0; i < 300; i++){
            Time.update();
            top.vel.set(8f, 0f);
            low.vel.set(-8f, 0f);
            top.update();
            low.update();
        }

        //ваниль сама пускает летуна за край карты на одну клетку (margin в UnitComp), дальше — нет
        assertTrue(top.x <= Layers.right(0) + tilesize, "летун с поверхности ушёл в полосу: x=" + top.x);
        assertTrue(low.x >= Layers.left(1) - tilesize, "летун из подземки ушёл в полосу: x=" + low.x);
        assertEquals(0, Layers.layerOfWorld(top.x));
        assertEquals(1, Layers.layerOfWorld(low.x));
    }

    @Test
    void switchNeedsOpenTile(){
        int w = loadWithSubsoil();
        int h = world.height();

        //над комнатой подземки — можно, даже летающему
        Unit flyer = UnitTypes.alpha.spawn(Team.sharded, (w / 2) * tilesize, (h / 2) * tilesize);
        Tile dest = Layers.switchTarget(flyer);
        assertNotNull(dest, "над комнатой спуск должен быть разрешён");
        assertEquals(w / 2 + Layers.offset, dest.x);

        //над сплошной породой — нельзя, хотя юнит ядра летает (так было в окне 06.12: alpha ушёл в породу).
        //С 10.12 в подземке есть пещеры, поэтому берём точку, под которой точно порода.
        assertTrue(UnitTypes.alpha.flying);
        Tile rockTop = null;
        for(int x = 1; x < w - 1 && rockTop == null; x++){
            for(int y = 1; y < h - 1; y++){
                Tile top = world.tile(x, y), low = Layers.below(top);
                if(!top.solid() && low != null && low.block() == Blocks.stoneWall){
                    rockTop = top;
                    break;
                }
            }
        }
        assertNotNull(rockTop);
        flyer.set(rockTop.worldx(), rockTop.worldy());
        assertNull(Layers.switchTarget(flyer), "в породу спускаться нельзя");
    }

    @Test
    void bulletsDieInGap(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;

        Bullet b = UnitTypes.dagger.weapons.first().bullet.create(null, Team.sharded, (w + 10) * tilesize, y * tilesize, 0f, 1f, 50f);
        assertNotNull(b);
        b.update();
        assertFalse(b.isAdded(), "пуля в мёртвой полосе должна исчезнуть");

        Bullet ok = UnitTypes.dagger.weapons.first().bullet.create(null, Team.sharded, 2 * tilesize, y * tilesize, 90f, 1f, 50f);
        ok.update();
        assertTrue(ok.isAdded(), "пуля на поверхности должна лететь дальше");
    }

    @Test
    void saveKeepsLayers(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;
        int x = Layers.offset + w / 2;
        world.tile(x, y).setBlock(Blocks.conveyor, Team.sharded, 1);
        int width = world.width();

        saves.mkdirs();
        SaveIO.save(saves.child("layers.msav"));
        reset();
        Layers.width = 0;
        SaveIO.load(saves.child("layers.msav"));

        assertTrue(Layers.enabled(), "раскладка должна найтись по полосе в сейве");
        assertEquals(width, world.width(), "второй раз карта расширяться не должна");
        assertTrue(state.rules.subsoil);
        assertSame(Blocks.conveyor, world.tile(x, y).block(), "конвейер внизу должен сохраниться");
        assertEquals(1, world.tile(x, y).build.rotation);
    }

    // ---------- этап 2 ----------

    @Test
    void rockHoldsFlyersBelow(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;
        float cx = (Layers.offset + w / 2) * tilesize;

        //летун в центре комнаты подземки тянется влево, в породу
        Unit low = UnitTypes.flare.spawn(Team.sharded, cx, y * tilesize);
        //такой же летун на поверхности спокойно пролетает над стенами — проверяем, что правка только под землёй
        Unit top = UnitTypes.flare.spawn(Team.sharded, (w / 2) * tilesize, y * tilesize);

        for(int i = 0; i < 300; i++){
            Time.update();
            low.vel.set(-6f, 0f);
            top.vel.set(-6f, 0f);
            low.update();
            top.update();
        }

        Tile on = world.tileWorld(low.x, low.y);
        assertFalse(Layers.rock(on.x, on.y), "летун под землёй залез в породу: " + on);
        assertTrue(low.x > (Layers.offset + w / 2 - Layers.roomRadius - 2) * tilesize, "летун ушёл за стену комнаты: x=" + low.x / tilesize);
        assertTrue(top.x < (w / 2 - Layers.roomRadius - 5) * tilesize, "на поверхности летун должен лететь дальше");
    }

    @Test
    void noSunBelow(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;

        world.tile(Layers.offset + w / 2, y).setBlock(Blocks.solarPanel, Team.sharded);
        world.tile(w / 2, y).setBlock(Blocks.solarPanel, Team.sharded);
        GeneratorBuild low = (GeneratorBuild)world.tile(Layers.offset + w / 2, y).build;
        GeneratorBuild top = (GeneratorBuild)world.tile(w / 2, y).build;
        low.updateTile();
        top.updateTile();

        assertEquals(0f, low.productionEfficiency, "солнечная панель под землёй не работает");
        assertTrue(top.productionEfficiency > 0f, "наверху панель работает");
    }

    @Test
    void flyersTargetOwnLayer(){
        int w = loadWithSubsoil();
        int y = world.height() / 2;

        //турель подземки ближе к летуну по прямой (через полосу), но достаться ей нельзя
        world.tile(5, y).setBlock(Blocks.duo, Team.sharded);
        world.tile(Layers.offset + 1, y).setBlock(Blocks.duo, Team.sharded);

        Unit flyer = UnitTypes.flare.spawn(state.rules.waveTeam, (w - 2) * tilesize, y * tilesize);
        FlyingAI ai = new FlyingAI();
        flyer.controller(ai);

        Teamc target = ai.targetFlag(flyer.x, flyer.y, BlockFlag.turret, true);
        assertNotNull(target);
        assertEquals(0, Layers.layerOfWorld(target.getX()), "летун выбрал цель на другом ярусе");

        state.teams.updateTeamStats();
        assertNotNull(state.teams.closestEnemyCore(flyer.x, flyer.y, state.rules.waveTeam), "наверху ядро видно");
        assertNull(state.teams.closestEnemyCore((Layers.offset + w / 2) * tilesize, y * tilesize, state.rules.waveTeam), "из подземки до ядра поверхности не дотянуться");
    }

    @Test
    void flyerWavesSpawnOverSurface() throws Exception{
        loadWithSubsoil();
        state.rules.airUseSpawns = false;
        assertTrue(spawner.getSpawns().size > 0, "на groundZero должны быть точки появления");

        var method = WaveSpawner.class.getDeclaredMethod("eachFlyerSpawn", int.class, Floatc2.class);
        method.setAccessible(true);
        FloatSeq xs = new FloatSeq();
        method.invoke(spawner, -1, (Floatc2)(x, y) -> xs.add(x));

        assertTrue(xs.size > 0);
        for(int i = 0; i < xs.size; i++){
            assertEquals(0, Layers.layerOfWorld(xs.get(i)), "летуны волны появились не над поверхностью: x=" + xs.get(i) / tilesize);
        }
    }

    /** Метка версии форка для сети: тип infinity и настоящий номер сборки (иначе сервер тип не сверяет). */
    @Test
    void forkVersionLabel(){
        Version.init();
        assertEquals("infinity", Version.type, "тип сборки форка");
        assertEquals(160, Version.build, "номер сборки — не custom build (-1)");
        assertEquals(8, Version.revision);
        assertEquals(2, ForkInfo.api);
    }
}
