package cn.shipan.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlinx.serialization.*
import kotlin.math.roundToInt

private val corner = RoundedCornerShape(12.dp)
private fun amount(x: Double?): String = when {
    x == null -> "未知"
    abs(x) >= 100 -> x.roundToInt().toString()
    else -> x.fmt().removeSuffix(".0")
}

private fun points(x: Double?) = x.price()
private fun portion(food: Food) = if (food.grams == 0.0) "整餐" else "${amount(food.grams)} g"
private fun unitAt(i: Int) = if (i == 0) "kcal" else "g"
private fun Meal.ready() = skipped || foods.isNotEmpty()
private fun Meal.total(i: Int): Double? = foods.sumOf { it.values[i] ?: return null }
private fun Food.summary() = values.mapIndexed { i, v ->
    when {
        v == null -> metrics[i] + "未知"
        i == 0 -> amount(v) + " kcal"
        else -> metrics[i] + " " + amount(v) + " g"
    }
}.joinToString("   ")

private fun Food.canAdjustOil() = (name.any { it in "炒煎炸" } || "用油" in source) &&
    (values[3] ?: -1.0) >= 5.0 && (values[0] ?: -1.0) >= 45.0
private fun Food.canAdjustSugar() = ("奶茶" in name || "糖量" in source) &&
    (values[2] ?: -1.0) >= 10.0 && (values[0] ?: -1.0) >= 40.0

// Keep local edits across a camera activity or a configuration change. No database write here.
private val draftSaver = Saver<List<Meal>, String>(
    save = { codec.encodeToString(it) },
    restore = { codec.decodeFromString<List<Meal>>(it) }
)

private enum class Sheet { Manual, Catalog, Reuse, Delete, Skip, Photo, SendText }

@Composable
fun Editor(day: Day, history: List<Day>, initialSlot: Int?, vm: MarketModel, idea: Meal?,
           onSave: (Meal) -> Unit, onDelete: (Int) -> Unit, onBack: () -> Unit) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val custom=remember(vm.endpoint) {runCatching {ServerRecognizer(vm.endpoint,vm.platform)}.getOrNull()}
    val remote:MealRecognizer?=if(vm.connected) vm.ai else custom
    val host=if(vm.connected) "DeepSeek（api.deepseek.com）" else custom?.host.orEmpty()
    var slot by rememberSaveable(day.date, initialSlot) {
        val hour = localNow().hour
        val current = when {
            hour < 10 -> 0
            hour < 16 -> 1
            hour < 21 -> 2
            else -> 3
        }
        val unlogged = slots.indices.filter { i -> day.plan.ratios[i] > 0 && day.meals.none { it.slot == i } }
        mutableIntStateOf(initialSlot ?: unlogged.firstOrNull { it >= current } ?: unlogged.firstOrNull() ?: current)
    }
    var sim by rememberSaveable { mutableStateOf(idea != null) }
    var side by rememberSaveable { mutableIntStateOf(0) }
    val index = slot * 2 + side
    val original = day.meals.find { it.slot == slot }
    var drafts by rememberSaveable(day.date, initialSlot, stateSaver = draftSaver) {
        mutableStateOf(List(slots.size * 2) { n ->
            idea?.takeIf { it.slot * 2 == n } ?: day.meals.find { it.slot == n / 2 } ?: Meal(n / 2, emptyList())
        })
    }
    val draft = drafts[index]
    val before = remember(day) { evaluate(day) }
    val candidates=remember(day,drafts,slot) {
        List(2) { i -> drafts[slot*2+i].takeIf {it.ready()}?.let {day.withMeal(it)} }
    }
    val forecasts=remember(candidates) { candidates.map {it?.let(::evaluate)} }
    val projections=remember(vm.market,day,candidates) { candidates.map {candidate ->
        candidate?.let {vm.market.forecast(day,it)}
    } }
    val after = forecasts[side]
    val projection=projections[side]
    val opening=vm.market.editOpen(day.date,STATUS)
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var editing by remember { mutableIntStateOf(-1) }
    var question by remember { mutableIntStateOf(-1) }
    var input by rememberSaveable { mutableStateOf("") }
    var photo by remember { mutableStateOf<MealInput.Photo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun update(meal: Meal) {
        if (meal.foods.size > 500) {
            message = "每餐最多 500 项。请先移除一些食物。"
            return
        }
        drafts = drafts.toMutableList().apply { set(index, meal) }
        question = -1
        message = ""
    }
    fun accept(food: Food) {
        val list = if (editing == -1 && food.grams == 0.0) mutableListOf<Food>() else draft.foods.toMutableList()
        if (editing in list.indices) list[editing] = food else list.add(food)
        update(Meal(slot, list))
        sheet = null
    }
    fun addItems(items: List<Food>) {
        val target = items.indices.maxByOrNull { i ->
            val f = items[i]
            when {
                f.canAdjustOil() -> 45.0
                f.canAdjustSugar() -> 40.0
                else -> (f.values[0] ?: -1.0) * 0.2
            }
        } ?: return
        update(Meal(slot, draft.foods + items))
        question = draft.foods.size + target
    }
    fun recognize(request: MealInput, service: MealRecognizer) {
        focus.clearFocus()
        busy = true
        sheet = null
        message = ""
        scope.launch {
            try {
                val items = withContext(Dispatchers.Default) { service.recognize(request) }
                if (items.isEmpty()) {
                    message = "没有识别出食物。可换个说法，或保留原文手填。"
                } else if (items.size + draft.foods.size > 500) {
                    message = "每餐最多 500 项，已保留输入。请减少识别内容。"
                } else {
                    addItems(items)
                    if (request is MealInput.Text) {
                        input = ""
                        message = "原文「${request.text}」\n已加入 ${items.size} 项，请对照原文补上未识别的食物。"
                    } else photo = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = aiError(e)+" 已保留输入，可重试或手填。"
            } finally {
                busy = false
            }
        }
    }
    fun launchChooser(which: Int) {
        focus.clearFocus()
        editing = -1
        when (which) {
            0,1 -> vm.platform.pickPhoto(which == 0) { jpeg ->
                if (jpeg.isNotBlank()) {
                    photo = MealInput.Photo(jpeg)
                    sheet = Sheet.Photo
                }
            }
            2 -> sheet = Sheet.Manual
            3 -> sheet = Sheet.Catalog
            4 -> sheet = Sheet.Reuse
            5 -> vm.platform.dictate { heard ->
                if (heard.isNotBlank()) input = listOf(input,heard).filter { it.isNotBlank() }.joinToString("，")
            }
        }
    }
    Column(Modifier.fillMaxSize().background(surfaceBg).imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack) { Text("取消", color = muted) }
            Text(if (sim) "试算对比" else if (original != null) "编辑餐食" else "记一餐",
                color = ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            TextButton(enabled = !busy, onClick = {
                if (sim) side = 0
                sim = !sim
                question = -1
            }) { Text(if (sim) "返回 A" else "先试一下", color = accent) }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Hint("${day.date}   ·   ${day.plan.mode}计划   ·   ${if (sim) "仅预览，取消不入账" else "确认后保存当前餐次"}")
            Tabs(slots, slot) {
                if (!busy) { slot = it; question = -1; message = "" }
            }
            if (sim) {
                Tabs(listOf("方案 A", "方案 B"), side) {
                    if (!busy) { side = it; question = -1; message = "" }
                }
                Hint(if (idea!=null) "方案 A 复用过去的搭配，方案 B 可自由调整。仅保存确认的方案。" else "两种方案各自从原记录开始。仅保存确认的方案，可清空后重新搭配。")
            }
            if (draft.skipped) {
                Block {
                    Text("已选择跳过${slots[slot]}", color = ink, fontWeight = FontWeight.Bold)
                    Hint("确认后本餐摄入计为 0，计入计划占比。")
                    TextButton(onClick = { update(original?.takeUnless { it.skipped } ?: Meal(slot, emptyList())) }) {
                        Text("改为记录食物")
                    }
                }
            } else {
                Block {
                    Row(Modifier.fillMaxWidth()) {
                        listOf("拍照", "相册", "手填", "食物库", "复用").forEachIndexed { i, label ->
                            Column(Modifier.weight(1f).clip(corner).clickable(enabled = !busy) { launchChooser(i) }
                                .padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                MealIcon(i)
                                Spacer(Modifier.height(5.dp))
                                Text(label, fontSize = 13.sp, color = ink)
                            }
                        }
                    }
                    OutlinedTextField(value = input, onValueChange = { input = it.take(2000) },
                        enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = corner, maxLines = 4,
                        placeholder = { Text("一碗米饭、番茄炒蛋和半杯奶茶", fontSize = 14.sp) })
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = !busy, onClick = { launchChooser(5) }) { Text("语音") }
                        Spacer(Modifier.weight(1f))
                        if (remote != null) {
                            TextButton(enabled = !busy && input.isNotBlank(),
                                onClick = { sheet = Sheet.SendText }) { Text(if(vm.connected) "DeepSeek 识别" else "在线识别") }
                        }
                        FilledTonalButton(enabled = !busy && input.isNotBlank(),
                            onClick = { recognize(MealInput.Text(input), LocalRecognizer(history)) }) { Text("本机识别") }
                    }
                    if(remote==null) Hint("本机识别支持食物库、历史记录和营养成分表文字；在「我的」填 DeepSeek Key 可识图。")
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (message.isNotEmpty()) Hint(message)
                    if (photo != null) TextButton(onClick = { sheet = Sheet.Photo }, enabled = !busy) {
                        Text("重新查看所选图片")
                    }
                }
                if (!busy) draft.foods.getOrNull(question)?.let { candidate ->
                    FollowUp(candidate, { question = -1 }) { changed ->
                        update(draft.copy(foods = draft.foods.toMutableList().apply { set(question, changed) }))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${slots[slot]} · ${draft.foods.size} 项", color = ink, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    if (draft.foods.isNotEmpty()) TextButton(enabled = !busy,
                        onClick = { update(Meal(slot, emptyList())) }) { Text("清空草稿", color = muted) }
                    TextButton(enabled = !busy, onClick = { sheet = Sheet.Skip }) { Text("跳过这餐") }
                }
                if (draft.foods.isEmpty()) Hint("输入吃过的食物，或点「手填」直接记整餐总量。")
                draft.foods.forEachIndexed { i, food ->
                    FoodLine(food, !busy, edit = { editing = i; sheet = Sheet.Manual },
                        replace = { editing = i; sheet = Sheet.Catalog },
                        remove = { update(draft.copy(foods = draft.foods.filterIndexed { j, _ -> j != i })) })
                }
                if (draft.foods.isNotEmpty()) {
                    Block {
                        Text("本餐合计", color = ink, fontWeight = FontWeight.Bold)
                        Row {
                            metrics.forEachIndexed { i, title ->
                                Column(Modifier.weight(if (i == 0) 1.22f else 1f)) {
                                    Hint("$title ${unitAt(i)}")
                                    NumberCell(amount(draft.total(i)))
                                }
                            }
                        }
                        if (metrics.indices.any { draft.total(it) == null }) Hint("未知值会保留，补全后再计算指数。")
                    }
                }
            }
            if (after != null || sim) Forecast(day.plan, slot, before, if (sim) forecasts else forecasts.take(1), side, projections)
            if (original != null && !sim) {
                TextButton(enabled = !busy, onClick = { sheet = Sheet.Delete }) {
                    Text("删除已保存的${slots[slot]}记录", color = muted)
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        HorizontalDivider(color = grid)
        Row(Modifier.fillMaxWidth().background(panel).padding(16.dp, 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val delta=projection?.delta
                Text("本次变化  "+delta.pointDelta()+" 点",color=tint(delta),fontSize=13.sp)
                Text("较前收  "+projection?.percent.pctText(),color=tint(projection?.percent),fontSize=13.sp)
                if(projection?.final!=null) Text("预计收盘  "+projection.closingPercent.pctText(),
                    color=tint(projection.closingPercent),fontSize=13.sp)
                else Hint(if(day.date<vm.today) "往日未收盘沿用前收" else "核对各餐后预计收盘")
                NumberCell("${points(projection?.before?:opening)} → ${points(projection?.after)}")
            }
            Button(enabled = !busy && draft.ready(), shape = corner, onClick = { onSave(draft) }) {
                Text(when {
                    draft.skipped -> "确认跳过"
                    sim -> "确认吃了"
                    original != null -> "保存修改"
                    else -> "确认入账"
                }, fontWeight = FontWeight.Bold)
            }
        }
    }

    val close = { sheet = null }
    when (sheet) {
        Sheet.Manual -> EditFood(draft.foods.getOrNull(editing), close, ::accept)
        Sheet.Catalog -> SearchFoods(draft.foods.getOrNull(editing), close, ::accept)
        Sheet.Reuse -> Reuse(history, slot, close) {
            update(Meal(slot, draft.foods + it.foods))
            close()
        }
        Sheet.Delete -> Confirm("删除${slots[slot]}记录？", "本餐会恢复为未记，相关指数和图表将重新计算。",
            "确认删除", close) { close(); onDelete(slot) }
        Sheet.Skip -> Confirm("跳过${slots[slot]}？", "将清空本餐草稿并预览零摄入。确认跳过后才会保存。",
            "预览跳过", close) { update(Meal(slot, emptyList(), skipped = true)); close() }
        Sheet.SendText -> if (remote != null) {
            Confirm("发送这段文字？", "仅将上方文字发送到 $host，用于拆分食物和估算营养。请勿填写个人信息。",
                "同意并识别", close) { recognize(MealInput.Text(input), remote) }
        }
        Sheet.Photo -> photo?.let { image ->
            AlertDialog(onDismissRequest = close,
                title = { Text(if (remote != null) "识别这张照片？" else "尚未设置图片识别") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Image(remember(image) { decodePreview(image.jpeg) }, "待识别餐食", Modifier.fillMaxWidth().height(150.dp).clip(corner),
                            contentScale = ContentScale.Fit)
                        if (vm.connected) {
                            Tabs(listOf("餐食照片", "营养成分表"), if (image.label) 1 else 0) {
                                photo = image.copy(label = it == 1)
                            }
                        }
                        Text(when {
                            remote == null -> "请在「我的」中配置 DeepSeek 或图片接口。照片不会上传。"
                            image.label -> "将照片发送到 $host，读取营养成分表并自动换算千焦为千卡。识别后请核对实际食用份量。"
                            else -> "将照片发送到 $host，用于识别食物或营养成分表并估算营养。请确认画面内没有隐私信息。"
                        })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { if(remote!=null) recognize(image,remote) else close() }) {
                        Text(if (remote != null) "同意上传并识别" else "知道了")
                    }
                },
                dismissButton = { TextButton(onClick = { photo = null; close() }) { Text("取消") } })
        }
        null -> Unit
    }
}

@Composable
private fun Block(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(panel, corner).border(1.dp, grid, corner).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun Hint(label: String) {
    Text(label, color = muted, fontSize = 12.sp, lineHeight = 18.sp)
}

@Composable
private fun NumberCell(value: String) {
    Text(value, color = ink, fontFamily = FontFamily.Monospace, fontSize = 16.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun MealIcon(index: Int) {
    val stroke = accent
    Canvas(Modifier.size(23.dp)) {
        val s = size.width / 24
        fun line(a: Int, b: Int, c: Int, d: Int) {
            drawLine(stroke, Offset(a*s, b*s), Offset(c*s, d*s), 1.6f*s)
        }
        fun box(x: Int, y: Int, w: Int, h: Int) {
            drawRoundRect(stroke, Offset(x*s, y*s), Size(w*s, h*s), CornerRadius(2*s), style = Stroke(1.6f*s))
        }
        when (index) {
            0 -> {
                box(2, 6, 20, 15)
                line(8, 3, 16, 3)
                drawCircle(stroke, 4*s, Offset(12*s, 13*s), style = Stroke(1.6f*s))
            }
            1 -> {
                box(3, 3, 18, 18)
                drawCircle(stroke, 1.8f*s, Offset(8*s, 8*s))
                line(3, 17, 9, 12); line(9, 12, 13, 16); line(13, 16, 18, 11); line(18, 11, 21, 14)
            }
            2 -> {
                line(3, 21, 21, 21); line(4, 17, 5, 13); line(4, 17, 8, 16)
                line(5, 13, 16, 2); line(8, 16, 19, 5); line(16, 2, 19, 5); line(13, 5, 16, 8)
            }
            3 -> {
                box(3, 3, 7, 7); box(14, 3, 7, 7); box(3, 14, 7, 7); box(14, 14, 7, 7)
            }
            4 -> {
                drawArc(stroke, 215f, 295f, false, Offset(3*s, 3*s), Size(18*s, 18*s), style = Stroke(1.6f*s))
                line(3, 2, 3, 8); line(3, 8, 9, 8); line(12, 6, 12, 12); line(12, 12, 16, 14)
            }
        }
    }
}

@Composable
private fun FoodLine(food: Food, enabled: Boolean, edit: () -> Unit, replace: () -> Unit, remove: () -> Unit) {
    Block {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(food.name, Modifier.weight(1f).clickable(enabled, onClick = edit), color = ink, fontWeight = FontWeight.Bold)
            Text(portion(food), Modifier.clickable(enabled, onClick = edit).padding(6.dp), color = accent,
                fontFamily = FontFamily.Monospace)
        }
        Text(food.summary(), fontSize = 12.sp, lineHeight = 19.sp, color = ink)
        Hint(food.source)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = enabled, onClick = edit) { Text(if (food.grams > 0) "改份量 / 营养" else "改总量") }
            TextButton(enabled = enabled, onClick = replace) { Text("替换") }
            TextButton(enabled = enabled, onClick = remove) { Text("移除", color = muted) }
        }
    }
}

@Composable
private fun FollowUp(item: Food, skip: () -> Unit, apply: (Food) -> Unit) {
    val oil = item.canAdjustOil()
    val sugar = !oil && item.canAdjustSugar()
    fun option(sign: Int): Food {
        if (!oil && !sugar) return item.scaled(item.grams * (1 + 0.2 * sign))
        val nutrient = if (oil) 3 else 2
        val values = item.values.toMutableList()
        values[0] = values[0]?.plus(sign * if (oil) 45 else 40)
        values[nutrient] = values[nutrient]?.plus(sign * if (oil) 5 else 10)
        val label = if (oil) "油" else "糖"
        return item.copy(values = values, source = item.source + " · ${if (sign < 0) "少" else "多"}$label")
    }
    val low = option(-1)
    val high = option(1)
    val focus = if (oil) "用油" else if (sugar) "糖量" else "份量"
    val delta = if (oil) "5 g" else if (sugar) "10 g" else "20%"
    Block {
        Text("${item.name}的${focus}如何？", color = accent, fontWeight = FontWeight.Bold)
        val range = if (item.values[0] == null) "热量未知" else
            "热量约 ${amount(low.values[0])}–${amount(high.values[0])} kcal"
        Hint("按${focus}增减 $delta 试算，$range。跳过则保留原估计。")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { apply(low) }) { Text("少 $delta") }
            TextButton(onClick = skip) { Text("跳过", color = muted) }
            TextButton(enabled = high.grams <= 100_000, onClick = { apply(high) }) { Text("多 $delta") }
        }
    }
}

@Composable
private fun Forecast(plan: Plan, slot:Int, before: Report, options: List<Report?>, selected: Int, projections:List<Projection?>) {
    val comparing = options.size == 2
    Block {
        Text(if (comparing) "模拟对比" else "入账预览", color = ink, fontWeight = FontWeight.Bold)
        Row {
            Text("累计摄入", Modifier.weight(1.12f), color = muted, fontSize = 12.sp)
            listOf("当前", if (comparing) "方案 A" else "预计", "方案 B").take(options.size + 1)
                .forEachIndexed { i, label ->
                    Text(label, Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 12.sp,
                        color = if (i == selected + 1) accent else muted)
                }
        }
        HorizontalDivider(color = grid)
        val reports = listOf(before) + options
        val ratio=plan.ratios[slot]/100.0
        if(ratio>0) {
            Row {
                Text(slots[slot]+"得分",Modifier.weight(1.12f),fontSize=13.sp)
                reports.forEach { report ->
                    Text(report?.points?.find {it.slot==slot}?.score.fmt(),Modifier.weight(1f),
                        color=accent,textAlign=TextAlign.End,fontSize=14.sp)
                }
            }
            Hint("本餐目标 "+metrics.indices.joinToString("  ") { i ->
                metrics[i]+(plan.low[i]*ratio).fmt(1)+"–"+(plan.high[i]*ratio).fmt(1)+unitOf(i)
            })
        } else Hint("本餐占比为零，只计入全天摄入和收盘。")
        Row {
            Text("个人状态",Modifier.weight(1.12f),color=ink,fontSize=12.sp)
            reports.forEachIndexed { i,_ ->
                val value=if(i==0) projections.filterNotNull().firstOrNull()?.before else projections[i-1]?.after
                Text(value.price(),Modifier.weight(1f),color=if(i==0) ink else tint(projections[i-1]?.percent),
                    fontSize=13.sp,textAlign=TextAlign.End)
            }
        }
        for (metric in metrics.indices) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(metrics[metric] + " " + unitAt(metric),
                    Modifier.weight(1.12f), color = ink, fontSize = 12.sp)
                reports.forEachIndexed { j, r ->
                    val value = when {
                        r == null -> "—"
                        else -> amount(r.totals[metric])
                    }
                    Text(value, Modifier.weight(1f), color = if (j == selected + 1) accent else ink,
                        textAlign = TextAlign.End, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                }
            }
        }
        HorizontalDivider(color = grid)
        Text("本餐分项变化 / 全天预计剩余", color = ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Hint("剩余按全天目标上下限计算。负数表示已超过对应界限。")
        for (i in metrics.indices) {
            Row {
                Text(metrics[i], color = muted, fontSize = 12.sp, modifier = Modifier.width(56.dp))
                options.forEach { option ->
                    val value = option?.totals?.get(i)
                    val delta = option?.points?.find {it.slot==slot}?.parts?.get(i)?.let { now -> before.points.find {it.slot==slot}?.parts?.get(i)?.let { now - it } }
                    val color = when {
                        delta == null || abs(delta) < 0.05 -> muted
                        delta > 0 -> up
                        else -> down
                    }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                        Text(if (delta == null) "—" else delta.signed()+" 分",
                            color = color, fontSize = 12.sp)
                        Text(when {
                            option == null -> "待添加"
                            value == null -> "未知"
                            else -> "${amount(plan.low[i] - value)} ~ ${amount(plan.high[i] - value)} ${unitAt(i)}"
                        }, color = ink, textAlign = TextAlign.End, fontSize = 12.sp)
                    }
                }
            }
        }
        if (options.getOrNull(selected)?.score == null)
            Hint("缺少营养值或未核对有计划占比的餐次时，暂不评分。")
    }
}

@Composable
private fun Confirm(title: String, content: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(content) },
        confirmButton = { TextButton(onClick = confirm) { Text(action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun SearchFoods(old: Food?, dismiss: () -> Unit, save: (Food) -> Unit) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Food?>(null) }
    val found = catalog.filter { it.name.contains(query.trim(), ignoreCase = true) }
    val chosen = selected
    if (chosen != null) {
        EditFood(chosen, { selected = null }, save)
        return
    }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(if (old == null) "食物库" else "替换${old.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("搜索食物") }, shape = corner)
                Hint("每 100 g 的估算值 · 点选后调整克数")
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                    if (found.isEmpty()) Hint("未找到食物，可退回手填。")
                    found.forEach { food ->
                        Row(Modifier.fillMaxWidth().clickable {
                            selected = food.scaled(old?.grams?.takeIf { it > 0 } ?: 100.0)
                        }.padding(vertical = 13.dp)) {
                            Text(food.name, Modifier.weight(1f), color = ink)
                            Text("${amount(food.values[0])} kcal", fontFamily = FontFamily.Monospace, color = accent)
                        }
                        HorizontalDivider(color = grid)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun Reuse(history: List<Day>, slot: Int, dismiss: () -> Unit, select: (Meal) -> Unit) {
    val choices = remember(history, slot) {
        history.sortedByDescending { it.date }.flatMap { d ->
            d.meals.filter { !it.skipped && it.foods.isNotEmpty() }.map { d.date to it }
        }.sortedBy { it.second.slot != slot }.distinctBy { it.second.foods }.take(24)
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("复用最近的餐食") },
        text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScroll(rememberScrollState())) {
                if (choices.isEmpty()) Hint("此账本还没有可以复用的餐食。")
                else Hint("点选整餐追加到草稿，保留来源和未知值。")
                choices.forEach { (date, meal) ->
                    Column(Modifier.fillMaxWidth().clickable { select(meal) }.padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Hint("$date · ${slots[meal.slot]} · " + (meal.total(0)?.let { "${amount(it)} kcal" } ?: "热量未知"))
                        Text(meal.foods.joinToString("、") { it.name }, color = ink, fontSize = 14.sp)
                    }
                    HorizontalDivider(color = grid)
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

private fun fieldText(number: Double?): String =
    number?.let { it.fmt(3).trimEnd('0').trimEnd('.') }.orEmpty()

@Composable
private fun EditFood(existing: Food?, dismiss: () -> Unit, save: (Food) -> Unit) {
    var whole by remember { mutableStateOf(existing == null || existing.grams == 0.0) }
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var grams by remember { mutableStateOf(fieldText(existing?.grams?.takeIf { it > 0 } ?: 100.0)) }
    var values by remember { mutableStateOf(existing?.values ?: List<Double?>(4) { null }) }
    var fields by remember { mutableStateOf(values.map { fieldText(it) }) }
    var baseWeight by remember { mutableDoubleStateOf(grams.toDoubleOrNull() ?: 100.0) }
    val weight = if (whole) 0.0 else grams.toDoubleOrNull() ?: -1.0
    val weightOk = whole || weight in 0.001..100_000.0
    val valid = (whole || name.isNotBlank()) && weightOk &&
        fields.indices.all { i -> fields[i].isBlank() || values[i]?.let { it in 0.0..1e8 } == true }
    fun changeWeight(text: String) {
        grams = text
        val g = text.toDoubleOrNull() ?: return
        if (g !in 0.001..100_000.0) return
        if (baseWeight > 0) {
            values = values.map { it?.times(g / baseWeight) }
            fields = values.map { fieldText(it) }
        }
        baseWeight = g
    }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(if (existing == null) "手填营养" else "调整份量和营养") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (existing == null) {
                    Tabs(listOf("整餐总量", "单项食物"), if (whole) 0 else 1) { whole = it == 0 }
                }
                OutlinedTextField(value = name, onValueChange = { name = it.take(60) }, modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (whole) "整餐名称（选填）" else "食物名称") }, singleLine = true, shape = corner)
                if (!whole) {
                    Numeric(grams, "份量 g", Modifier.fillMaxWidth(), ::changeWeight)
                    Hint("下方是当前份量的总营养。修改克数后按比例换算。")
                } else if (existing == null) Hint("整餐总量会替换本餐草稿中的所有条目。")
                for (row in 0..1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (i in row * 2..row * 2 + 1) {
                            Numeric(fields[i], "${metrics[i]} ${unitAt(i)}", Modifier.weight(1f)) { text ->
                                fields = fields.toMutableList().apply { set(i, text) }
                                values = values.toMutableList().apply { set(i, text.toDoubleOrNull()) }
                            }
                        }
                    }
                }
                Hint("留空表示未知，确定没有摄入才填 0。")
                if (!weightOk) Hint("请填写 0.001 至 100000 g 的份量。")
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = {
                val source = existing?.source ?: if (whole) "整餐手填" else "手填"
                save(Food(name.trim().ifBlank { "整餐" }, weight, values, source))
            }) { Text("更新草稿") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun Numeric(value: String, title: String, modifier: Modifier, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { raw ->
        val s = raw.replace('，', '.').replace(',', '.')
        if (s.length <= 13 && s.all { it in '0'..'9' || it == '.' } && s.count { it == '.' } <= 1) change(s)
    }, singleLine = true, label = { Text(title, fontSize = 12.sp) }, modifier = modifier, shape = corner,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}
