package mindustry.world.blocks.environment;

import mindustry.content.*;

/**
 * INF: порода мёртвой полосы между ярусами. По ней {@link mindustry.world.Layers} узнаёт раскладку карты,
 * поэтому ставить её где-то ещё нельзя: в редакторе блока нет.
 * Своего спрайта нет — выглядит как каменная стена.
 */
public class LayerGap extends StaticWall{

    public LayerGap(String name){
        super(name);
        //0 — чтобы load() не искал варианты subsoil-gap1, subsoil-gap2: их нет в атласе
        variants = 0;
        inEditor = false;
    }

    @Override
    public void load(){
        super.load();

        StaticWall base = (StaticWall)Blocks.stoneWall;
        region = base.region;
        variants = base.variants;
        variantRegions = base.variantRegions;
        large = base.large;
        split = base.split;
        fullIcon = base.fullIcon;
        uiIcon = base.uiIcon;
    }
}
