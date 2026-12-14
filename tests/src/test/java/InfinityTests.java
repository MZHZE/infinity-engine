import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.core.GameState.*;
import mindustry.game.*;
import mindustry.game.Schematic.*;
import mindustry.input.*;
import mindustry.type.*;
import org.junit.jupiter.api.*;

import java.io.*;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

/** INF: возможности форка помимо подземки (ForkInfo.api 2) — схемы любого размера и рисунок поверх предмета. */
public class InfinityTests{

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

    /** Схема больше ванильных 128x128 и 16384 блоков записывается и читается обратно без потерь. */
    @Test
    void bigSchematicReadsBack() throws Exception{
        int w = 300, h = 220;
        Seq<Stile> tiles = new Seq<>();
        for(int x = 0; x < w; x++){
            for(int y = 0; y < h; y++){
                if((x + y) % 3 == 0) tiles.add(new Stile(Blocks.copperWall, x, y, null, (byte)0));
            }
        }
        assertTrue(tiles.size > 128 * 128, "блоков больше ванильного предела");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Schematics.write(new Schematic(tiles, new StringMap(), w, h), out);
        Schematic back = Schematics.read(new ByteArrayInputStream(out.toByteArray()));
        assertEquals(w, back.width);
        assertEquals(h, back.height);
        assertEquals(tiles.size, back.tiles.size);
        Stile last = back.tiles.peek();
        assertEquals(Blocks.copperWall, last.block);
        assertTrue(last.x > 128 && last.y > 128, "координаты за ванильным пределом целы");
    }

    /** Рамка выделения под схему не обрезается до 64 клеток. */
    @Test
    void selectionIsNotClamped(){
        var area = Placement.normalizeArea(10, 10, 510, 410, 0, false, maxSchematicSize);
        assertEquals(500, area.x2 - area.x);
        assertEquals(400, area.y2 - area.y);
    }

    /** Превью: до 130 клеток — как в ванили (32 пикселя на клетку), крупнее — мельче, картинка не больше предела. */
    @Test
    void previewShrinksForHugeSchematics(){
        assertEquals(32f, Schematics.previewResolution(64, 64));
        assertEquals(32f, Schematics.previewResolution(128, 128));
        float res = Schematics.previewResolution(2000, 900);
        assertTrue(res < 32f && res > 0f);
        assertTrue((2000 + 2) * res <= (128 + 4) * 32 + 0.5f, "картинка превью не больше предела: " + (2000 + 2) * res);
    }

    /** Рисунок поверх предмета: без крючка ничего не зовётся, с крючком — зовётся с теми же координатами. */
    @Test
    void itemGlowHook(){
        float[] got = new float[4];
        Item.drawGlow(Items.copper, 1f, 2f, 3f);
        Item.drawGlow(null, 1f, 2f, 3f);
        Items.copper.glow = (item, x, y, size) -> {
            got[0] = x; got[1] = y; got[2] = size; got[3]++;
        };
        try{
            Item.drawGlow(Items.copper, 5f, 6f, 7f);
            Item.drawGlow(Items.lead, 9f, 9f, 9f);
        }finally{
            Items.copper.glow = null;
        }
        assertArrayEquals(new float[]{5f, 6f, 7f, 1f}, got);
    }
}
