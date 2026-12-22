package dev.taesang.pathmaker;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.*;

public class PathMaker implements ClientModInitializer {

    record Mix(Block block, int weight, int color) {}
    record Mood(String label, double width, double wobble, List<Mix> ground,
                Block deco, int decoChance, Block post, int postEvery) {}
    /** ground=true 는 지면 교체, false 는 지면 위에 놓는 장식 */
    record Ghost(BlockPos pos, Block block, int color, boolean ground) {}

    private static final Map<String, Mood> MOODS = new LinkedHashMap<>();
    private static final int RGB_DIRT = 0xC8A050, RGB_BROWN = 0x8B5A2B, RGB_GRAY = 0x9A9A9A,
            RGB_GREEN = 0x5FA83C, RGB_DARK = 0x6B7F5A, RGB_SAND = 0xE6D58A, RGB_PINK = 0xF4A6C8,
            RGB_WOOD = 0x6E4A2A, RGB_LIGHT = 0xFFD050, RGB_WHITE = 0xE8F4FF;

    private static BlockPos start, end;
    private static String moodId = "forest";
    private static long seed = 1;
    private static boolean visible = false;
    private static List<Ghost> ghosts = List.of();
    private static ClientLevel ghostLevel;
    private static int ticks;
    private static final List<BlockPos> waypoints = new ArrayList<>();
    private static boolean hud = true, unloaded = false;
    /** 아직 놓지 않은 블록 수 / 인벤토리 보유 수 */
    record Row(Block block, int need, int have) {}
    private static List<Row> rows = List.of();
    private static final Map<Long, BlockPos> heights = new HashMap<>();

    static void mood(String id, Mood m) { MOODS.put(id, m); }
    static Mix mix(Block b, int w, int c) { return new Mix(b, w, c); }

    @Override
    public void onInitializeClient() {
        mood("forest", new Mood("숲속 오솔길", 2.4, 3.0, List.of(
                mix(Blocks.DIRT_PATH, 50, RGB_DIRT), mix(Blocks.COARSE_DIRT, 25, RGB_BROWN),
                mix(Blocks.ROOTED_DIRT, 15, RGB_BROWN), mix(Blocks.MOSS_BLOCK, 10, RGB_GREEN)),
                Blocks.FERN, 14, Blocks.OAK_FENCE, 0));
        mood("village", new Mood("아늑한 마을길", 3.2, 1.5, List.of(
                mix(Blocks.DIRT_PATH, 55, RGB_DIRT), mix(Blocks.GRAVEL, 25, RGB_GRAY),
                mix(Blocks.COBBLESTONE, 20, RGB_GRAY)),
                Blocks.SHORT_GRASS, 6, Blocks.OAK_FENCE, 9));
        mood("cherry", new Mood("벚꽃 산책로", 2.8, 2.5, List.of(
                mix(Blocks.DIRT_PATH, 60, RGB_DIRT), mix(Blocks.PACKED_MUD, 25, RGB_BROWN),
                mix(Blocks.COARSE_DIRT, 15, RGB_BROWN)),
                Blocks.PINK_PETALS, 35, Blocks.OAK_FENCE, 11));
        mood("ruins", new Mood("이끼 낀 폐허길", 3.0, 2.0, List.of(
                mix(Blocks.MOSSY_COBBLESTONE, 30, RGB_DARK), mix(Blocks.CRACKED_STONE_BRICKS, 20, RGB_GRAY),
                mix(Blocks.ANDESITE, 20, RGB_GRAY), mix(Blocks.MOSS_BLOCK, 18, RGB_GREEN),
                mix(Blocks.GRAVEL, 12, RGB_GRAY)),
                Blocks.MOSS_CARPET, 10, Blocks.COBBLESTONE_WALL, 7));
        mood("desert", new Mood("사막 교역로", 3.0, 2.2, List.of(
                mix(Blocks.SANDSTONE, 45, RGB_SAND), mix(Blocks.SMOOTH_SANDSTONE, 30, RGB_SAND),
                mix(Blocks.PACKED_MUD, 25, RGB_BROWN)),
                Blocks.DEAD_BUSH, 5, Blocks.SANDSTONE_WALL, 12));
        mood("snow", new Mood("설원의 밤길", 2.6, 2.0, List.of(
                mix(Blocks.DIRT_PATH, 40, RGB_DIRT), mix(Blocks.GRAVEL, 30, RGB_GRAY),
                mix(Blocks.COARSE_DIRT, 30, RGB_BROWN)),
                Blocks.SNOW, 12, Blocks.SPRUCE_FENCE, 8));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var mood = ClientCommands.literal("mood");
            MOODS.forEach((id, m) -> mood.then(ClientCommands.literal(id).executes(c -> {
                moodId = id;
                c.getSource().sendFeedback(Component.literal("무드: " + m.label()));
                return refresh(c.getSource());
            })));

            dispatcher.register(ClientCommands.literal("pathmaker")
                    .executes(PathMaker::help)
                    .then(point("start", true))
                    .then(point("end", false))
                    .then(addPoint())
                    .then(ClientCommands.literal("undo").executes(c -> {
                        if (waypoints.isEmpty()) {
                            c.getSource().sendError(Component.literal("지울 경유점이 없어요."));
                            return 0;
                        }
                        BlockPos gone = waypoints.remove(waypoints.size() - 1);
                        c.getSource().sendFeedback(Component.literal("경유점 삭제: " + gone.toShortString()));
                        return refresh(c.getSource());
                    }))
                    .then(ClientCommands.literal("hud").executes(c -> {
                        hud = !hud;
                        c.getSource().sendFeedback(Component.literal("재료 오버레이 " + (hud ? "켜짐" : "꺼짐")));
                        return 1;
                    }))
                    .then(mood)
                    .then(ClientCommands.literal("reroll").executes(c -> {
                        seed++;
                        return refresh(c.getSource());
                    }))
                    .then(ClientCommands.literal("materials").executes(PathMaker::materials))
                    .then(ClientCommands.literal("clear").executes(c -> {
                        start = end = null;
                        waypoints.clear();
                        rows = List.of();
                        heights.clear();
                        visible = false;
                        ghosts = List.of();
                        c.getSource().sendFeedback(Component.literal("홀로그램을 지웠어요."));
                        return 1;
                    })));
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (ghostLevel != null && mc.level != ghostLevel) {  // 차원 이동/접속 종료
                start = end = null;
                waypoints.clear();
                rows = List.of();
                heights.clear();
                visible = false;
                ghosts = List.of();
                ghostLevel = null;
            } else if (visible && mc.level != null && ++ticks % 40 == 0) {
                generate(mc.level);  // 새로 로드된 청크 반영
            }
            if (visible && mc.player != null && ticks % 10 == 0) count(mc);
        });

        LevelRenderEvents.BEFORE_GIZMOS.register(context -> render());
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pathmaker", "materials"),
                (graphics, delta) -> drawHud(graphics));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> point(String name, boolean isStart) {
        return ClientCommands.literal(name)
                .executes(c -> setPoint(c.getSource(), isStart, aimed()))
                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> setPoint(c.getSource(), isStart, new BlockPos(
                                                IntegerArgumentType.getInteger(c, "x"),
                                                IntegerArgumentType.getInteger(c, "y"),
                                                IntegerArgumentType.getInteger(c, "z")))))));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> addPoint() {
        return ClientCommands.literal("add")
                .executes(c -> addWaypoint(c.getSource(), aimed()))
                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> addWaypoint(c.getSource(), new BlockPos(
                                                IntegerArgumentType.getInteger(c, "x"),
                                                IntegerArgumentType.getInteger(c, "y"),
                                                IntegerArgumentType.getInteger(c, "z")))))));
    }

    private static int addWaypoint(FabricClientCommandSource src, BlockPos pos) {
        if (start == null || ghostLevel != Minecraft.getInstance().level) {
            src.sendError(Component.literal("먼저 /pathmaker start 로 시작점을 지정하세요."));
            return 0;
        }
        waypoints.add(pos);
        src.sendFeedback(Component.literal("경유점 " + waypoints.size() + ": " + pos.toShortString()));
        return refresh(src);
    }

    /** 시작점 → 경유점 → 끝점을 모두 지나는 곡선 (centripetal Catmull-Rom), 촘촘한 점 목록 */
    private static List<double[]> centerline() {
        List<double[]> pts = new ArrayList<>();
        List<BlockPos> raw = new ArrayList<>();
        raw.add(start);
        raw.addAll(waypoints);
        raw.add(end);
        for (BlockPos b : raw) {
            double[] q = {b.getX() + 0.5, b.getZ() + 0.5};
            if (pts.isEmpty() || dist(pts.get(pts.size() - 1), q) >= 1) pts.add(q);
        }
        if (pts.size() < 2) return pts;
        List<double[]> out = new ArrayList<>();
        out.add(pts.get(0));
        int n = pts.size();
        for (int i = 0; i < n - 1; i++) {
            double[] p1 = pts.get(i), p2 = pts.get(i + 1);
            double[] p0 = i > 0 ? pts.get(i - 1) : new double[]{2 * p1[0] - p2[0], 2 * p1[1] - p2[1]};
            double[] p3 = i + 2 < n ? pts.get(i + 2) : new double[]{2 * p2[0] - p1[0], 2 * p2[1] - p1[1]};
            double t1 = Math.sqrt(dist(p0, p1));
            double t2 = t1 + Math.sqrt(dist(p1, p2));
            double t3 = t2 + Math.sqrt(dist(p2, p3));
            int steps = (int) (dist(p1, p2) * 4) + 1;
            for (int k = 1; k <= steps; k++) {
                double t = t1 + (t2 - t1) * k / steps;
                double[] a1 = lerp(p0, p1, t / t1);
                double[] a2 = lerp(p1, p2, (t - t1) / (t2 - t1));
                double[] a3 = lerp(p2, p3, (t - t2) / (t3 - t2));
                double[] b1 = lerp(a1, a2, t / t2);
                double[] b2 = lerp(a2, a3, (t - t1) / (t3 - t1));
                out.add(lerp(b1, b2, (t - t1) / (t2 - t1)));
            }
        }
        return out;
    }

    private static double dist(double[] a, double[] b) {
        return Math.hypot(b[0] - a[0], b[1] - a[1]);
    }

    private static double[] lerp(double[] a, double[] b, double t) {
        return new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t};
    }

    private static double length(List<double[]> line) {
        double sum = 0;
        for (int i = 1; i < line.size(); i++) sum += dist(line.get(i - 1), line.get(i));
        return sum;
    }

    /** 조준 중인 블록, 없으면 발밑 */
    private static BlockPos aimed() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            return hit.getBlockPos();
        }
        return mc.player.blockPosition().below();
    }

    private static int setPoint(FabricClientCommandSource src, boolean isStart, BlockPos pos) {
        ClientLevel level = Minecraft.getInstance().level;
        if (ghostLevel != level) {
            start = end = null;
            waypoints.clear();
            heights.clear();
        }
        ghostLevel = level;
        if (isStart) start = pos; else end = pos;
        src.sendFeedback(Component.literal((isStart ? "시작점: " : "끝점: ") + pos.toShortString()));
        return refresh(src);
    }

    private static int refresh(FabricClientCommandSource src) {
        if (start == null || end == null) return 1;
        double len = length(centerline());
        if (len > 300) {
            visible = false;
            src.sendError(Component.literal("길이는 300블록까지예요. 나눠서 만들어 주세요."));
            return 0;
        }
        visible = true;
        generate(Minecraft.getInstance().level);
        src.sendFeedback(Component.literal(MOODS.get(moodId).label() + " 홀로그램 " + ghosts.size() + "칸"));
        return 1;
    }

    private static int help(CommandContext<FabricClientCommandSource> c) {
        var src = c.getSource();
        src.sendFeedback(Component.literal("§ePathMaker§r (클릭하면 채팅창에 입력돼요)"));
        link(src, "시작점 지정", "/pathmaker start");
        link(src, "끝점 지정", "/pathmaker end");
        link(src, "경유점 추가 (곡선)", "/pathmaker add");
        link(src, "마지막 경유점 삭제", "/pathmaker undo");
        link(src, "재료 화면 표시 켜기/끄기", "/pathmaker hud");
        link(src, "무드 선택", "/pathmaker mood ");
        link(src, "모양 다시 뽑기", "/pathmaker reroll");
        link(src, "필요한 재료", "/pathmaker materials");
        link(src, "지우기", "/pathmaker clear");
        return 1;
    }

    private static void link(FabricClientCommandSource src, String label, String cmd) {
        src.sendFeedback(Component.literal("§b▶ " + label + "§7  " + cmd)
                .withStyle(s -> s.withClickEvent(new ClickEvent.SuggestCommand(cmd))));
    }

    private static int materials(CommandContext<FabricClientCommandSource> c) {
        if (ghosts.isEmpty()) {
            c.getSource().sendError(Component.literal("먼저 시작점과 끝점을 지정하세요."));
            return 0;
        }
        Map<Block, Integer> count = new LinkedHashMap<>();
        ghosts.forEach(g -> count.merge(g.block(), 1, Integer::sum));
        c.getSource().sendFeedback(Component.literal("§e필요한 블록§r"));
        count.forEach((b, n) -> c.getSource().sendFeedback(b.getName().copy().append(" × " + n)));
        return 1;
    }

    /** 좌표마다 고정된 난수 (0~1) */
    private static double rand(int x, int z, int salt) {
        long h = seed * 341873128712L + x * 132897987541L + z * 42317861L + salt * 911382323L;
        h = (h ^ (h >>> 30)) * 0xbf58476d1ce4e5b9L;
        h = (h ^ (h >>> 27)) * 0x94d049bb133111ebL;
        h ^= h >>> 31;
        return (h >>> 11) * 0x1.0p-53;
    }

    private static BlockPos surface(ClientLevel level, int x, int z) {
        if (!level.hasChunk(x >> 4, z >> 4)) return null;
        long key = BlockPos.asLong(x, 0, z);
        BlockPos known = heights.get(key);
        if (known != null) return known;
        BlockPos p = new BlockPos(x, level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1, z);
        // 나뭇잎, 통나무, 풀, 쌓인 눈은 지나쳐 실제 지면까지 내려감
        while (p.getY() > level.getMinY()) {
            BlockState s = level.getBlockState(p);
            boolean skip = s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS)
                    || (s.getFluidState().isEmpty()
                        && (s.getCollisionShape(level, p).isEmpty() || s.is(Blocks.SNOW)));
            if (!skip) break;
            p = p.below();
        }
        heights.put(key, p);
        return p;
    }

    private static void generate(ClientLevel level) {
        Mood m = MOODS.get(moodId);
        unloaded = false;
        List<double[]> line = centerline();
        double len = Math.max(1, length(line));
        double p1 = rand(0, 0, 1) * Math.PI * 2, p2 = rand(0, 0, 2) * Math.PI * 2;
        // 경유점을 직접 찍었으면 자동 흔들림은 줄여서 의도한 모양을 유지
        double amp = Math.min(m.wobble(), len / 8) * (waypoints.isEmpty() ? 1 : 0.25);

        Map<Long, int[]> cells = new LinkedHashMap<>();
        List<double[]> posts = new ArrayList<>();
        double nextPost = m.postEvery() / 2.0;
        int side = 1;
        double d = 0;
        for (int i = 0; i < line.size(); i++) {
            double[] here = line.get(i);
            if (i > 0) d += dist(line.get(i - 1), here);
            double[] from = line.get(Math.max(0, i - 1)), to = line.get(Math.min(line.size() - 1, i + 1));
            double span = Math.max(1e-6, dist(from, to));
            double nx = -(to[1] - from[1]) / span, nz = (to[0] - from[0]) / span;
            // 양 끝은 정확히 지정점, 중간은 완만하게 휘어짐
            double off = Math.sin(Math.PI * d / len) * amp
                    * (0.75 * Math.sin(d / 9 + p1) + 0.35 * Math.sin(d / 3.7 + p2));
            double cx = here[0] + nx * off;
            double cz = here[1] + nz * off;
            double r = m.width() / 2 + 0.35 * Math.sin(d / 4.5 + p2);
            for (int x = (int) Math.floor(cx - r - 1); x <= cx + r + 1; x++) {
                for (int z = (int) Math.floor(cz - r - 1); z <= cz + r + 1; z++) {
                    double dist = Math.hypot(x + 0.5 - cx, z + 0.5 - cz);
                    // 가장자리는 듬성듬성
                    if (dist <= r - 0.4 || (dist <= r + 0.5 && rand(x, z, 3) < 0.4)) {
                        cells.put(BlockPos.asLong(x, 0, z), new int[]{x, z});
                    }
                }
            }
            if (m.postEvery() > 0 && d >= nextPost) {
                posts.add(new double[]{cx + nx * side * (r + 1.3), cz + nz * side * (r + 1.3)});
                side = -side;
                nextPost += m.postEvery();
            }
        }

        List<Ghost> out = new ArrayList<>();
        for (int[] c : cells.values()) {
            int x = c[0], z = c[1];
            BlockPos p = surface(level, x, z);
            if (p == null) { unloaded = true; continue; }
            if (!level.getBlockState(p).getFluidState().isEmpty()) {  // 물 위는 다리
                out.add(new Ghost(p.above(), Blocks.SPRUCE_PLANKS, RGB_WOOD, true));
                continue;
            }
            int total = m.ground().stream().mapToInt(Mix::weight).sum();
            // 2x2 단위 난수를 섞어 재료가 자연스럽게 뭉치게 함
            double roll = rand(x, z, 4) < 0.5 ? rand(x >> 1, z >> 1, 5) : rand(x, z, 6);
            int pick = (int) (roll * total);
            for (Mix mx : m.ground()) {
                if ((pick -= mx.weight()) < 0) {
                    out.add(new Ghost(p, mx.block(), mx.color(), true));
                    break;
                }
            }
        }
        // 장식은 길 바로 바깥의 자연 지면 위에 (흙길 위에는 식물을 심을 수 없음)
        Set<Long> border = new LinkedHashSet<>();
        for (int[] c : cells.values()) {
            for (int[] dir : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                long key = BlockPos.asLong(c[0] + dir[0], 0, c[1] + dir[1]);
                if (!cells.containsKey(key)) border.add(key);
            }
        }
        for (long key : border) {
            int x = BlockPos.getX(key), z = BlockPos.getZ(key);
            if (rand(x, z, 7) * 100 >= m.decoChance()) continue;
            BlockPos p = surface(level, x, z);
            if (p == null || !level.getBlockState(p).getFluidState().isEmpty()) continue;
            int color = m.deco() == Blocks.PINK_PETALS ? RGB_PINK
                    : m.deco() == Blocks.SNOW ? RGB_WHITE : RGB_GREEN;
            out.add(new Ghost(p.above(), m.deco(), color, false));
        }
        for (double[] post : posts) {
            BlockPos p = surface(level, (int) Math.floor(post[0]), (int) Math.floor(post[1]));
            if (p == null || !level.getBlockState(p).getFluidState().isEmpty()) continue;
            out.add(new Ghost(p.above(1), m.post(), RGB_WOOD, false));
            out.add(new Ghost(p.above(2), Blocks.LANTERN, RGB_LIGHT, false));
        }
        ghosts = out;
    }

    /** 남은 블록 수와 인벤토리 보유량 집계 */
    private static void count(Minecraft mc) {
        Map<Block, Integer> need = new LinkedHashMap<>();
        for (Ghost g : ghosts) {
            if (!mc.level.getBlockState(g.pos()).is(g.block())) need.merge(g.block(), 1, Integer::sum);
        }
        List<Row> list = new ArrayList<>();
        need.forEach((block, n) -> {
            Item item = block.asItem();
            int have = 0;
            for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
                ItemStack stack = mc.player.getInventory().getItem(i);
                if (stack.is(item)) have += stack.getCount();
            }
            list.add(new Row(block, n, have));
        });
        list.sort((a, b) -> b.need() - a.need());
        rows = list;
    }

    /** 직접 만들어야 하는 블록의 재료 안내 */
    private static String recipe(Block b) {
        if (b == Blocks.DIRT_PATH) return "흙 + 삽";
        if (b == Blocks.COARSE_DIRT) return "흙2+자갈2 → 4개";
        if (b == Blocks.PACKED_MUD) return "진흙+밀";
        if (b == Blocks.MOSSY_COBBLESTONE) return "조약돌+덩굴/이끼";
        if (b == Blocks.CRACKED_STONE_BRICKS) return "석재 벽돌 굽기";
        if (b == Blocks.ANDESITE) return "섬록암+조약돌 → 2개";
        if (b == Blocks.SMOOTH_SANDSTONE) return "사암 굽기";
        if (b == Blocks.SANDSTONE) return "모래 4";
        if (b == Blocks.LANTERN) return "횃불+철 조각8";
        if (b == Blocks.OAK_FENCE || b == Blocks.SPRUCE_FENCE) return "판자4+막대2 → 3개";
        return "";
    }

    private static void drawHud(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (!hud || !visible || mc.player == null || mc.level != ghostLevel) return;
        int width = 170, x = g.guiWidth() - width - 4, y = 4;
        int height = 16 + Math.max(1, rows.size()) * 20 + (unloaded ? 11 : 0);
        g.fill(x, y, x + width, y + height, 0x90000000);
        g.text(mc.font, "남은 재료 (보유/필요)", x + 4, y + 4, 0xFFFFE080, true);
        y += 16;
        if (rows.isEmpty()) g.text(mc.font, "완성!", x + 4, y + 4, 0xFF80FF80, true);
        for (Row r : rows) {
            g.item(new ItemStack(r.block()), x + 3, y);
            int color = r.have() >= r.need() ? 0xFF80FF80 : 0xFFFFFFFF;
            String head = r.have() + "/" + r.need() + " ";
            g.text(mc.font, r.block().getName(), x + 23, y, color, true);
            g.text(mc.font, head + recipe(r.block()), x + 23, y + 9, color, true);
            y += 20;
        }
        if (unloaded) g.text(mc.font, "일부 구간 미로드 (가까이 가면 반영)", x + 4, y, 0xFFFF9090, true);
    }

    private static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (!visible || mc.player == null || mc.level != ghostLevel) return;
        BlockPos me = mc.player.blockPosition();
        for (Ghost g : ghosts) {
            BlockPos p = g.pos();
            if (p.distSqr(me) > 80 * 80) continue;
            if (mc.level.getBlockState(p).is(g.block())) continue;  // 완성된 칸은 숨김
            AABB box = g.ground()
                    ? new AABB(p.getX() + 0.04, p.getY() + 1.005, p.getZ() + 0.04,
                               p.getX() + 0.96, p.getY() + 1.04, p.getZ() + 0.96)
                    : new AABB(p).deflate(0.25);
            Gizmos.cuboid(box, GizmoStyle.strokeAndFill(
                    0xFF000000 | g.color(), 1.5f, 0x70000000 | g.color()));
        }
    }
}
