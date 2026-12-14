package mindustry.world;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.entities.EntityCollisions.*;
import mindustry.gen.*;
import mindustry.graphics.*;

import static mindustry.Vars.*;

/**
 * INF: подземный ярус (Subsoil).
 * Ярусы лежат стопкой в одной решётке, поэтому сейвы, сеть, поиск пути, туман и ссылки построек работают как есть:
 * [поверхность W][мёртвая полоса G][подземка W]. Клетка подземки под (x, y) — это (x + offset, y).
 * Раскладку не храним отдельно: она читается с самой карты по блоку полосы {@link Blocks#subsoilGap}.
 */
public class Layers{
    /** Ширина полосы для новых карт, в клетках. Шире самой большой дальности (луч Сверхновой — 100 клеток),
     * поэтому турели и юниты не дотягиваются через неё и ближнее наведение править не надо. */
    public static final int defaultGap = 128;
    /** Полуширина открытой комнаты, которую выгрызаем в центре подземки на тестовой карте. */
    public static final int roomRadius = 20;

    /** Ширина одного яруса в клетках; 0 — на карте ярусов нет. */
    public static int width;
    /** Ширина мёртвой полосы на текущей карте. */
    public static int gap;
    /** Сдвиг подземки по x в клетках (width + gap). */
    public static int offset;
    /** Подземку просили в правилах новой игры. World.loadMap кладёт сюда правила из окна «Своя игра»:
     * они попадают в state.rules только после загрузки карты. */
    public static boolean requested;

    /** Свет под землёй: почти полная тьма, видно только у ламп, построек со своим светом и юнитов. */
    public static final Color ambient = new Color(0.01f, 0.01f, 0.03f, 0.92f);
    /** Насколько видны «призраки» построек поверхности, когда смотришь снизу. */
    public static float ghostAlpha = 0.3f;

    private static @Nullable SolidPred rockBase;
    /** Порода держит всех под землёй: своя проверка юнита плюс сплошные стены. Без выделения памяти на кадр. */
    private static final SolidPred rockPred = (x, y) -> rock(x, y) || (rockBase != null && rockBase.solid(x, y));

    public static boolean enabled(){
        return width > 0;
    }

    /** @return 0 — поверхность, 1 — подземка. Граница — середина полосы. */
    public static int layerOf(int tileX){
        return enabled() && tileX >= width + gap / 2 ? 1 : 0;
    }

    public static int layerOfWorld(float x){
        return layerOf(World.toTile(x));
    }

    public static boolean inGap(int tileX){
        return enabled() && tileX >= width && tileX < offset;
    }

    public static boolean inGapWorld(float x){
        return inGap(World.toTile(x));
    }

    /** x внутри своего яруса — его и показываем игроку. */
    public static int localX(int tileX){
        return layerOf(tileX) == 1 ? tileX - offset : tileX;
    }

    /** Левая граница яруса в мировых единицах (как left = 0 у ванильных границ карты). */
    public static float left(int layer){
        return layer == 1 ? offset * tilesize : 0f;
    }

    /** Правая граница яруса в мировых единицах (как right = world.unitWidth() у ванили). */
    public static float right(int layer){
        return (layer == 1 ? offset + width : width) * tilesize;
    }

    /** Та же точка (x, y) на другом ярусе. */
    public static @Nullable Tile toLayer(Tile tile, int layer){
        if(!enabled() || tile == null) return null;
        int from = layerOf(tile.x);
        if(from == layer) return tile;
        return world.tile(tile.x + (layer == 1 ? offset : -offset), tile.y);
    }

    public static @Nullable Tile below(Tile tile){
        return tile == null || layerOf(tile.x) == 1 ? null : toLayer(tile, 1);
    }

    public static @Nullable Tile above(Tile tile){
        return tile == null || layerOf(tile.x) == 0 ? null : toLayer(tile, 0);
    }

    public static boolean sameLayer(float x1, float x2){
        return !enabled() || layerOfWorld(x1) == layerOfWorld(x2);
    }

    /** Ширина поверхности: для расчётов «от центра карты» (волны летунов и т.п.). */
    public static int surfaceWidth(){
        return enabled() ? width : world.width();
    }

    /** Ярус, на который смотрит камера. */
    public static int cameraLayer(){
        return enabled() && Core.camera != null ? layerOfWorld(Core.camera.position.x) : 0;
    }

    /** Камера под землёй: включаем тьму, гасим погоду, рисуем призраков. */
    public static boolean darkView(){
        return cameraLayer() == 1;
    }

    /** Левый и правый край яруса камеры в клетках — для миникарты. */
    public static int viewLeft(){
        return cameraLayer() == 1 ? offset : 0;
    }

    public static int viewRight(){
        return !enabled() ? world.width() : cameraLayer() == 1 ? offset + width : width;
    }

    /** Сплошная порода: статичные стены (и полоса). Сквозь неё под землёй не ходят и не летают. */
    public static boolean rock(int x, int y){
        Tile tile = world.tile(x, y);
        return tile == null || (tile.block().solid && tile.block().isStatic());
    }

    /** Проверка движения для юнита под землёй: его собственная (может быть null у летающих) плюс порода. */
    public static SolidPred rockCheck(@Nullable SolidPred base){
        rockBase = base;
        return rockPred;
    }

    /**
     * Чужой ярус не показываем (10.12.2026). Раньше камеру не пускали к полосе и не давали отдалиться — при посадке
     * ядра кадр широкий, и камера «отлетала» вбок от ядра. Теперь камера свободна, как в ванили, а всё, что за краем
     * своего яруса, закрыто цветом «за краем карты»:
     *  - drawGapCover (низкий слой, сразу над тьмой стен): ближняя половина полосы — чёрная, как пустота за картой;
     *    летающие своего яруса, вылетевшие за край (волны прилетают из-за карты), рисуются поверх и видны;
     *  - drawMask (под погодой, над юнитами, пулями и эффектами): дальняя половина полосы и весь чужой ярус.
     * Обычные прямоугольники в координатах мира — работают и с пикселизацией, и с bloom (без scissor и буферов).
     */
    public static void drawGapCover(Color color){
        cover(color, false);
    }

    public static void drawMask(Color color){
        cover(color, true);
    }

    private static void cover(Color color, boolean far){
        if(!enabled() || Core.camera == null) return;
        Camera cam = Core.camera;
        float pad = tilesize * 8f, half = tilesize / 2f;
        float camL = cam.position.x - cam.width / 2f - pad, camR = cam.position.x + cam.width / 2f + pad;
        float y = cam.position.y - cam.height / 2f - pad, h = cam.height + pad * 2f;
        //середина полосы: по ней же делится layerOf
        float mid = (width + gap / 2) * tilesize - half;
        float from, to;
        if(cameraLayer() == 0){
            float edge = width * tilesize - half;
            from = far ? mid : edge;
            to = far ? camR : mid;
        }else{
            float edge = offset * tilesize - half;
            from = far ? camL : mid;
            to = far ? mid : edge;
        }
        from = Math.max(from, camL);
        to = Math.min(to, camR);
        if(to <= from) return;
        Draw.color(color);
        Fill.crect(from, y, to - from, h);
        Draw.color();
    }

    /** Часть полной карты (клавиша M), где лежит ярус камеры, в координатах экрана; null — ярусов нет. */
    public static @Nullable Rect mapClip(Rect bounds, Rect out){
        if(!enabled()) return null;
        float scale = bounds.width / world.width();
        return out.set(bounds.x + viewLeft() * scale, bounds.y, (viewRight() - viewLeft()) * scale, bounds.height);
    }

    /** Призраки: полупрозрачные постройки поверхности поверх подземки, чтобы внизу не теряться. */
    public static void drawGhosts(){
        if(!darkView()) return;

        Camera cam = Core.camera;
        float shift = offset * tilesize;
        int x0 = World.toTile(cam.position.x - cam.width / 2f - shift) - 4, x1 = World.toTile(cam.position.x + cam.width / 2f - shift) + 4;
        int y0 = World.toTile(cam.position.y - cam.height / 2f) - 4, y1 = World.toTile(cam.position.y + cam.height / 2f) + 4;
        x0 = Math.max(x0, 0);
        x1 = Math.min(x1, width - 1);

        for(int x = x0; x <= x1; x++){
            for(int y = y0; y <= y1; y++){
                Tile tile = world.tile(x, y);
                if(tile == null || tile.build == null || !tile.isCenter()) continue;

                Building build = tile.build;
                Block block = build.block;
                float size = block.size * tilesize;

                Draw.color(1f, 1f, 1f, ghostAlpha);
                Draw.rect(block.fullIcon, build.x + shift, build.y, block.rotate ? build.rotdeg() : 0f);

                Lines.stroke(1f, Tmp.c1.set(build.team.color).a(ghostAlpha + 0.2f));
                Lines.rect(build.x + shift - size / 2f, build.y - size / 2f, size, size);
            }
        }
        Draw.reset();
    }

    /** Зовётся первой строкой World.endMapLoad, до WorldLoadEndEvent: всё остальное увидит уже готовую карту. */
    public static void onMapLoad(){
        detect(world.tiles);

        if(!enabled() && (requested || state.rules.subsoil)){
            expand();
        }
        requested = false;
    }

    /** Ищет полосу в нижнем ряду карты. Если раскладка не сходится с шириной карты — ярусов нет. */
    public static void detect(Tiles tiles){
        width = gap = offset = 0;
        if(tiles == null || tiles.width == 0 || tiles.height == 0) return;

        int start = -1, count = 0;
        for(int x = 0; x < tiles.width; x++){
            Tile tile = tiles.get(x, 0);
            if(tile != null && tile.block() == Blocks.subsoilGap){
                if(start == -1) start = x;
                count++;
            }else if(start != -1){
                break;
            }
        }

        if(start > 0 && start * 2 + count == tiles.width){
            width = start;
            gap = count;
            offset = start + count;
        }
    }

    /** Достраивает справа полосу и подземку того же размера. Старые клетки остаются на своих местах. */
    static void expand(){
        Tiles old = world.tiles;
        int w = old.width, h = old.height, g = defaultGap;
        if(w == 0 || h == 0) return;

        Tiles tiles = new Tiles(w * 2 + g, h);
        for(Tile tile : old){
            tiles.set(tile.x, tile.y, tile);
        }

        //центр подземки: комната с медью и свинцом, чтобы было где поставить первый бур
        int cx = w + g + w / 2, cy = h / 2;
        int r = Math.min(roomRadius, Math.min(w, h) / 3);
        long seed = genSeed >= 0 ? genSeed : Mathf.rand.nextInt(1 << 24);
        genSeed = -1;

        for(int x = w; x < w * 2 + g; x++){
            for(int y = 0; y < h; y++){
                if(x < w + g){
                    tiles.set(x, y, new Tile(x, y, Blocks.stone, Blocks.air, Blocks.subsoilGap));
                }else{
                    tiles.set(x, y, generate(x, y, x - w - g, w, h, cx, cy, r, seed));
                }
            }
        }

        world.tiles = tiles;
        detect(tiles);
        Log.info("[Layers] Subsoil added: layer @x@, gap @, map is now @x@", w, h, g, tiles.width, tiles.height);
    }

    /** Зерно генерации подземки: задать заранее (проверки) или -1 — случайное. Сбрасывается после достройки. */
    public static long genSeed = -1;

    /** Пороги шума генерации (0..1): чем выше, тем реже. Подобраны так, чтобы открытого было ~12–18% яруса. */
    public static float caveLevel = 0.64f, lakeLevel = 0.66f, deepLevel = 0.75f, hotLevel = 0.77f, magmaLevel = 0.83f;

    /**
     * Клетка подземки (этап 3, 10.12.2026). Почти всё — порода (каменная стена на каменном полу), в ней:
     *  - пещеры: пятна шума, где породы нет;
     *  - подземные озёра в пещерах: вода, в середине глубокая; в горячих местах — расплавленный шлак;
     *  - тёплые карманы: горячий камень и магматическая порода — ванильный термогенератор работает на них сам;
     *  - богатые жилы: руды гуще, чем на поверхности, и лежат и под породой — проходка их вскрывает.
     *    Титан и торий — подальше от стартовой комнаты;
     *  - стартовая комната в центре (медь и свинец), вокруг неё обод породы в 3 клетки, и сплошная порода по краю яруса.
     * Только ванильные блоки: свои (мода) движок не знает.
     */
    static Tile generate(int x, int y, int lx, int w, int h, int cx, int cy, int r, long seed){
        int s = (int)seed;
        boolean edge = lx <= 0 || y <= 0 || lx >= w - 1 || y >= h - 1;
        float dstStart = Mathf.dst(x, y, cx, cy);
        boolean room = dstStart <= r;
        Block floor = Blocks.stone, ore = Blocks.air, wall = Blocks.stoneWall;
        if(room){
            wall = Blocks.air;
            if(Mathf.within(x, y, cx - r / 2f, cy, 4f)) ore = Blocks.oreCopper;
            if(Mathf.within(x, y, cx + r / 2f, cy, 4f)) ore = Blocks.oreLead;
            return new Tile(x, y, floor, ore, wall);
        }
        //край яруса и обод вокруг стартовой комнаты (3 клетки) — сплошная порода: наружу из комнаты — проходкой
        if(edge || dstStart <= r + 3) return new Tile(x, y, floor, ore, wall);

        boolean cave = noise(s, 3, 1f / 26f, lx, y) > caveLevel;
        float hot = noise(s + 7, 2, 1f / 40f, lx, y);
        float lake = noise(s + 3, 2, 1f / 34f, lx, y);
        if(hot > magmaLevel) floor = Blocks.magmarock;
        else if(hot > hotLevel) floor = Blocks.hotrock;
        if(cave){
            wall = Blocks.air;
            if(lake > lakeLevel){
                floor = hot > hotLevel ? Blocks.slag : lake > deepLevel ? Blocks.deepwater : Blocks.water;
            }
        }
        if(!floor.asFloor().isLiquid){
            //жилы — гуще, чем на поверхности; ценные — подальше от комнаты
            if(noise(s + 11, 2, 1f / 14f, lx, y) > 0.77f) ore = Blocks.oreCopper;
            else if(noise(s + 13, 2, 1f / 14f, lx, y) > 0.77f) ore = Blocks.oreLead;
            else if(noise(s + 17, 2, 1f / 16f, lx, y) > 0.79f) ore = Blocks.oreCoal;
            else if(noise(s + 29, 2, 1f / 16f, lx, y) > 0.82f) ore = Blocks.oreScrap;
            else if(dstStart > 30f && noise(s + 19, 2, 1f / 15f, lx, y) > 0.8f) ore = Blocks.oreTitanium;
            else if(dstStart > 60f && noise(s + 23, 2, 1f / 15f, lx, y) > 0.84f) ore = Blocks.oreThorium;
        }
        return new Tile(x, y, floor, ore, wall);
    }

    static float noise(int seed, int octaves, float scale, int x, int y){
        return (float)arc.util.noise.Simplex.noise2d(seed, octaves, 0.5, scale, x, y);
    }

    /**
     * Центр камеры остаётся на своём ярусе (с запасом в четверть кадра за край, как у ванильной камеры за краем
     * карты, но не дальше трети полосы — чтобы ярус камеры не «перещёлкнулся»). Края кадра не ограничиваем: чужой
     * ярус закрыт маской (drawMask), поэтому при посадке ядра и сильном отдалении камера никуда не уезжает.
     */
    public static void clampCamera(Camera cam){
        if(!enabled()) return;
        int layer = layerOfWorld(cam.position.x);
        float margin = Math.min(cam.width / 4f, gap * tilesize / 3f);
        cam.position.x = Mathf.clamp(cam.position.x, left(layer) - margin, right(layer) + margin);
    }

    /** Клавиша вида: переносит юнита игрока в ту же точку другого яруса, если там можно стоять. */
    public static void switchPlayer(){
        if(!enabled() || player == null) return;

        //сеть подключим на этапе сейвов и мультиплеера: сейчас переход решал бы клиент, а не сервер
        if(net.client()){
            ui.showInfoToast(Core.bundle.get("layers.client"), 2.5f);
            return;
        }

        Unit unit = player.unit();
        if(unit == null || unit.dead() || unit instanceof BlockUnitc) return;

        Tile dest = switchTarget(unit);
        if(dest == null){
            ui.showInfoToast(Core.bundle.get(layerOfWorld(unit.x) == 0 ? "layers.blocked.down" : "layers.blocked.up"), 2.5f);
            return;
        }

        float dx = dest.worldx() - World.toTile(unit.x) * tilesize;
        unit.set(unit.x + dx, unit.y);
        unit.snapInterpolation();
        Core.camera.position.x += dx;
    }

    /** Куда юнит попадёт на другом ярусе, или null, если туда нельзя.
     * Клетка должна быть открытой даже для летающих: юнит ядра на Серпуло летает, а в породу пускать нельзя. */
    public static @Nullable Tile switchTarget(Unit unit){
        if(!enabled() || unit == null) return null;

        Tile from = world.tileWorld(unit.x, unit.y);
        Tile dest = from == null ? null : toLayer(from, 1 - layerOf(from.x));

        if(dest == null || dest.solid() || !unit.canPass(dest.x, dest.y)) return null;
        return dest;
    }
}
