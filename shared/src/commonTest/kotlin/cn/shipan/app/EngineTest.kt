package cn.shipan.app

import kotlin.test.*

class EngineTest {
    @Test fun noObservationHoldsThePreviousAverageWithoutInflatingTheCount() {
        val samples=listOf(null,50.0,90.0,null,null,null,30.0,null,0.0)
        assertEquals(listOf(null,50.0,90.0,90.0,90.0,90.0,30.0,30.0,0.0),carryForward(samples))
        val short=movingAverage(samples,3)
        assertNull(short.first())
        assertEquals(Average(70.0,2),short[2])
        assertEquals(short[2],short[5])
        assertEquals(Average(30.0,1),short[6])
        assertEquals(Average(15.0,2),short.last())
        assertEquals(Average(42.5,4),movingAverage(samples,30).last())
    }
    @Test fun sevenAndThirtyDayAveragesUseDifferentCalendarWindows() {
        val samples=(1..31).map {it.toDouble()} + listOf(null,null)
        assertEquals(Average(28.0,7),movingAverage(samples,7).last())
        assertEquals(Average(16.5,30),movingAverage(samples,30).last())
        assertEquals(listOf(null,null),movingAverage(listOf(null,null),7))
    }
    @Test fun statusKeepsGrowingPastTheDailyLimit() {
        val days=(0L..399L).map { closed(it,100.0) }
        val market=MarketData(days.reversed(),days.last().date,date,false)
        val series=market.daily(STATUS).takeLast(days.size)
        assertTrue(series.last().close!!*40>19000)
        assertTrue(series.all { it.percent!! in 1.46..1.48 })
        assertTrue(series.zipWithNext().all { (a,b)-> a.close==b.bar!!.open })
        assertEquals(series.last().close,groupQuotes(series,3).last().close)
    }
    @Test fun incompleteDaysDoNotSettleAndEditsReplaceTheOldGain() {
        val preview=closed(1,25.0).copy(closed=false)
        val days=listOf(closed(0,100.0),preview,Day(date.plusDays(2)),closed(4,60.0))
        fun quotes(input:List<Day>)=MarketData(input,date.plusDays(4),date,false).daily(STATUS).takeLast(5)
        val history=quotes(days)
        assertEquals(history[0].close,history[3].held)
        assertTrue(history.last().close!!<history.first().close!!)
        assertNull(history[2].bar)
        val revised=quotes(days.drop(1)+closed(0,50.0))
        assertTrue(revised.last().close!!<history.last().close!!)
        assertEquals(3000.0,quotes(emptyList()).last().held!!*40,1e-8)
    }
    @Test fun rewardsDistinguishBalanceFromOverOrUnderEating() {
        assertEquals(40.0,earnedPoints(100.0,List(4){100.0}),0.0)
        assertTrue(earnedPoints(98.8,listOf(95.0,100.0,100.0,100.0))>0.0)
        assertEquals(-30.0,earnedPoints(0.0,List(4){0.0}),0.0)
        assertEquals(1000.0,marketReport(closed(0,250.0),STATUS,25.0).score!!*40,0.0)
        assertTrue(marketReport(closed(0,250.0),STATUS,75.0).score!!*40 ==2700.0)
        fun testGain(kcal:Double,protein:Double=110.0)=evaluate(day(
            Meal(0,listOf(Food("测试",100.0,listOf(kcal,protein,110.0,110.0))))
        ).copy(closed=true)).gain()!!
        assertTrue(testGain(130.0)>0)
        assertTrue(testGain(90.0)>0.0)
        assertTrue(testGain(110.0,50.0)<0)
        assertTrue(testGain(120.0)>0)
        assertTrue(testGain(125.0)<testGain(121.0) && testGain(135.0)>0 && testGain(170.0)<0)
    }
    @Test fun editsChangeProjectedStatusButCannotAwardPointsBeforeClose() {
        val demo=extendedDemo(date)
        val today=demo.last()
        val tea=today.meals.last().foods.single()
        val edited=today.copy(meals=today.meals.dropLast(1)+Meal(3,listOf(tea.scaled(250.0))))
        val history=MarketData(demo,date,date,true).at(date,STATUS)
        val editedHistory=MarketData(demo.dropLast(1)+edited,date,date,true).at(date,STATUS)
        assertEquals(history.base,editedHistory.base)
        assertEquals(history.percent,editedHistory.percent)
        assertNotEquals(history.kcal,editedHistory.kcal)
        assertTrue(demo.filter { it.closed }.mapNotNull { evaluate(it).gain() }.distinct().size>15)
    }
    @Test fun simulatedHistoryIsReproducibleAndRespectsExistingEntries() {
        val original=demoDays(date)
        val demo=extendedDemo(date,original)
        assertEquals(90,demo.size)
        assertEquals(original,demo.takeLast(30))
        assertEquals(demo,extendedDemo(date,demo))
        assertEquals(demo,extendedDemo(date))
        assertEquals(90,demo.map { it.date }.distinct().size)
        assertTrue(demo.take(60).all { it.closed && evaluate(it).score!=null })
    }
    @Test fun goalIndicesRewardMatchingAndRecomputeForEachMeal() {
        val pair = day(Meal(0,listOf(Food("早餐",100.0,listOf(25.0,12.5,25.0,25.0)))),
            Meal(1,listOf(Food("午餐",100.0,listOf(35.0,47.5,35.0,35.0)))))
        val cut=marketReport(pair,4,75.0)
        val gain=marketReport(pair,5,75.0)
        assertTrue(cut.points.first().score>gain.points.first().score)
        for (index in 4..5) {
            assertTrue(marketReport(pair,index,75.0).score!!>75)
            assertEquals(1.0,indexWeights(index).sum(),0.0001)
            assertNull(marketReport(day(),index,75.0).score)
        }
    }
    @Test fun sectorCandlesUseTheSelectedSubscoreIncludingWeeklyClose() {
        val days = demoDays(date)
        val market=MarketData(days,date,date,true)
        val d=days.last()
        for(metric in metrics.indices) {
            val quote=market.at(d.date,metric)
            val r=marketReport(d,metric,quote.base!!)
            val scores=r.points.map {it.score}+quote.base
            assertEquals(quote.base,r.bar!!.open,0.0)
            assertEquals(scores.max(),r.bar.high,0.0)
            assertEquals(scores.min(),r.bar.low,0.0)
            assertEquals(r.score,quote.close)
            assertEquals(quote.close,market.series(metric,2,d).last().close)
        }
    }
    private val date = LocalDate(2026, 12, 30)
    private val plan = Plan(low = List(4) { 100.0 }, high = List(4) { 120.0 })
    private fun food(value: Double) = Food("测试餐", 100.0, List(4) { value })
    private fun meal(slot: Int, value: Double) = Meal(slot, listOf(food(value)))
    private fun day(vararg meals: Meal) = Day(date, plan, meals.toList())
    private fun closed(offset: Long, value: Double) =
        day(meal(0, value)).copy(date = date.plusDays(offset), closed = true)

    @Test fun suggestionDoesNotChangeHistoryOrUseFutureRecords() {
        val days = demoDays(date)
        val today = days.last()
        val suggestion = nextIdea(today, days)!!
        assertEquals(2, suggestion.slot)
        assertTrue(days.dropLast(1).any { suggestion in it.meals })
        assertNull(nextIdea(today, listOf(today.copy(date = date.plusDays(1), meals = listOf(suggestion)))))
        assertNull(nextIdea(today.copy(closed = true), days))
        assertEquals(demoDays(date), days)
    }

    @Test fun scoreCoversBothSidesOfRangeAndRoundsOnlyTheIndex() {
        val item = Food("测试餐", 100.0, listOf(50.0, 110.0, 150.0, 270.0))
        val report = evaluate(day(Meal(0, listOf(item))).copy(closed = true))
        assertEquals(listOf(58.8, 100.0, 79.2, 0.0), report.parts.map { kotlin.math.round(it!!*10)/10 })
        assertEquals(59.5, report.score!!, 1e-8)
    }

    @Test fun sameSlotDoesNotAdvanceTwiceAndSnackOnlyAddsIntake() {
        val breakfast = Meal(0, listOf(food(10.0), food(15.0)))
        val report = evaluate(day(breakfast, meal(1, 35.0), meal(3, 30.0)))
        assertEquals(0.35, report.fraction, 1e-8)
        assertEquals(listOf(100.0, 100.0), report.points.map { it.score })
        assertEquals(Bar(date, 100.0, 100.0, 100.0, 100.0), report.bar)
    }

    @Test fun snackHasNoScoreUntilThereIsAPlannedShare() {
        val snack = day(meal(3, 10.0))
        assertNull(evaluate(snack).score)
        assertEquals(List(4) { 10.0 }, evaluate(snack).totals)
        val customPlan = plan.copy(ratios = listOf(20, 30, 40, 10))
        assertEquals(100.0, evaluate(snack.copy(plan = customPlan)).score!!, 1e-8)
    }

    @Test fun skippedAndMissingAreDistinct() {
        val empty = evaluate(day().copy(closed = true))
        assertNull(empty.bar)
        assertNull(empty.score)
        assertTrue(empty.totals.all { it == null })
        val skipped = evaluate(day(Meal(0, emptyList(), skipped = true)))
        assertEquals(0.25, skipped.fraction, 1e-8)
        assertEquals(Bar(date, 0.0, 0.0, 0.0, 0.0), skipped.bar)
    }

    @Test fun unknownMetricPreservesOtherTotalsAndEarlierPoints() {
        val item = Food("手填", 100.0, listOf(30.0, null, 15.0, 10.0))
        val report = evaluate(day(meal(0, 20.0), Meal(1, listOf(item))).copy(closed = true))
        assertEquals(listOf(50.0, null, 35.0, 30.0), report.totals)
        assertEquals(listOf(0), report.points.map { it.slot })
        assertNull(report.score)
        assertNull(report.bar)
    }

    @Test fun closingAddsFullDayScoreToRangeWithoutAddingAMeal() {
        val report = evaluate(closed(0, 25.0))
        assertEquals(1.0, report.fraction, 1e-8)
        assertEquals(1, report.points.size)
        assertEquals(Bar(date, 100.0, 100.0, 27.1, 27.1), report.bar)
    }

    @Test fun simulationEditsAndDeletionKeepIndependentMealOrder() {
        val original = day(meal(1, 35.0), meal(0, 25.0))
        val edited = original.copy(meals = listOf(meal(1, 14.0), original.meals.last()))
        val simulated = edited.copy(meals = edited.meals + meal(2, 41.0))
        assertEquals(listOf(0, 1), evaluate(edited).points.map { it.slot })
        assertEquals(listOf(100.0, 43.4), evaluate(edited).points.map { it.score })
        assertEquals(100.0, evaluate(simulated).score!!, 1e-8)
        assertEquals(100.0, evaluate(original).score!!, 1e-8)
        assertEquals(evaluate(edited), evaluate(simulated.copy(meals = simulated.meals.dropLast(1))))
        assertEquals(1, evaluate(edited.copy(meals = edited.meals.drop(1))).points.size)
    }

    @Test fun aggregationUsesOnlyValidClosesAndRespectsIsoWeekAcrossNewYear() {
        val days = listOf(
            closed(5, 70.0), closed(0, 80.0), closed(1, 60.0),
            closed(2, 95.0), closed(3, 10.0).copy(closed = false),
            Day(date.plusDays(4), plan, closed = true)
        )
        val daily=MarketData(days,date.plusDays(5),date,false).daily(STATUS).takeLast(6)
        val weeks=groupQuotes(daily,2)
        val months=groupQuotes(daily,3)
        assertEquals(listOf(3,1),weeks.map {it.bar!!.count})
        assertEquals(listOf(2,2),months.map {it.bar!!.count})
        assertEquals(daily[2].close,weeks.first().close)
        assertEquals(daily[1].close,months.first().close)
        assertEquals(daily[2].bar!!.open,months.last().bar!!.open,0.0)
    }

    @Test fun changedPlanOnlyAffectsNewSnapshot() {
        val before = closed(0, 80.0)
        val after = before.copy(date = date.plusDays(1), plan = plan.copy(low = List(4) { 80.0 }))
        assertEquals(100.0, evaluate(after).score!!, 1e-8)
        assertEquals(86.8, evaluate(before).score!!, 1e-8)
    }

    @Test fun percentRequiresANonzeroBaseline() {
        assertNull(change(null, 80.0))
        assertNull(change(84.0, null))
        assertNull(change(84.0, 0.0))
        assertEquals(5.0, change(84.0, 80.0)!!, 1e-8)
        assertEquals(-100.0, change(0.0, 80.0)!!, 1e-8)
    }

    @Test fun textSplitsDishesAndScalesPortions() {
        val items = parseFoods("中午吃了一碗米饭、番茄炒蛋和半杯奶茶")
        assertEquals(listOf("米饭", "番茄炒蛋", "奶茶"), items.map { it.name })
        assertEquals(0.5, items.last().grams / parseFoods("一杯奶茶").single().grams, 1e-8)
        assertEquals(listOf(150.0, 100.0, 250.0),
            parseFoods("米饭150克、两个鸡蛋、250ml牛奶").map { it.grams })
        assertTrue(parseFoods("未识别的菜").isEmpty())
    }

    @Test fun localRecognitionRecognizesHistoryFoodsAndScalesPortions() {
        val older = Day(date.minusDays(2), plan, listOf(
            Meal(0, listOf(Food("Oatly燕麦奶", 250.0, listOf(120.0, 2.5, 16.0, 3.5), "手填"))),
            Meal(1, listOf(Food("生椰拿铁", 400.0, listOf(220.0, 4.0, 26.0, 11.0), "DeepSeek 估算")))
        ))
        val newer = Day(date.minusDays(1), plan, listOf(
            Meal(0, listOf(Food("Oatly燕麦奶", 200.0, listOf(100.0, 2.0, 14.0, 3.0), "手填"))),
            Meal(1, listOf(Food("轻食套餐(低脂)", 0.0, listOf(480.0, 38.0, 46.0, 14.0), "整餐手填"))),
            Meal(2, listOf(Food("米饭", 320.0, listOf(371.2, 8.32, 82.88, 0.96), "本地估算 · 份量待核对")))
        ))
        val seededDay = Day(date, plan, listOf(
            Meal(0, listOf(Food("Oatly燕麦奶", 999.0, listOf(999.0, 99.0, 99.0, 99.0), "模拟估算")))
        ), seeded = true)
        val history = listOf(older, newer, seededDay)

        // Most recent non-seeded entry wins, case-insensitive match, scales by grams and default serving.
        val items = parseFoods("一杯生椰拿铁、oatly燕麦奶100ml和一碗米饭", history)
        assertEquals(listOf("生椰拿铁", "Oatly燕麦奶", "米饭"), items.map { it.name })
        assertEquals(400.0, items[0].grams, 1e-8)
        assertEquals(listOf(220.0, 4.0, 26.0, 11.0), items[0].values)
        assertTrue(items[0].source.startsWith("历史记录"))
        assertEquals(100.0, items[1].grams, 1e-8)
        assertEquals(listOf(50.0, 1.0, 7.0, 1.5), items[1].values)
        // Built-in auto-estimate in history does not corrupt default serving of 米饭 (200g).
        assertEquals(200.0, items[2].grams, 1e-8)

        // Whole-meal (grams = 0.0) and regex special characters in name scale safely without dividing by zero.
        val whole = parseFoods("半份轻食套餐(低脂)", history).single()
        assertEquals(0.0, whole.grams, 0.0)
        assertEquals(listOf(240.0, 19.0, 23.0, 7.0), whole.values)
    }

    @Test fun localRecognitionParsesNutritionFactsTable() {
        val gb = """
            无糖燕麦奶
            营养成分表
            项目 每100毫升 NRV%
            能量 210千焦 2%
            蛋白质 1.2克 2%
            脂肪 1.5克 3%
            反式脂肪 0克 0%
            碳水化合物 7.5克 3%
            钠 45毫克 2%
        """.trimIndent()
        val oat = parseFoods(gb).single()
        assertEquals("无糖燕麦奶", oat.name)
        assertEquals(100.0, oat.grams, 1e-8)
        assertEquals(listOf(50.2, 1.2, 7.5, 1.5), oat.values)
        assertTrue(oat.source.startsWith("营养成分表"))

        // Scales from per-100g to actual eaten grams, and handles parenthesized units & kcal directly.
        val scaled = parseFoods("高蛋白威化 每100g 能量(千焦) 1674 蛋白质(克) 20 脂肪(克) 12 碳水化合物(克) 50 吃了50g").single()
        assertEquals("高蛋白威化", scaled.name)
        assertEquals(50.0, scaled.grams, 1e-8)
        assertEquals(listOf(200.0, 10.0, 25.0, 6.0), scaled.values)

        // Per-serving basis with kcal and missing nutrient preserved as null.
        val bar = parseFoods("蛋白棒 每份(45g) 热量 180kcal 蛋白质 15g 脂肪 5g").single()
        assertEquals("蛋白棒", bar.name)
        assertEquals(45.0, bar.grams, 1e-8)
        assertEquals(listOf(180.0, 15.0, null, 5.0), bar.values)

        // Skips trans/saturated fat even when appearing before total fat.
        val reordered = parseFoods("营养成分表 每100g 能量 837kJ 反式脂肪 0g 饱和脂肪 2g 脂肪 8.5g 蛋白质 6g 碳水 30g").single()
        assertEquals(8.5, reordered.values[3]!!, 1e-8)
    }

    @Test fun demoIsReproducibleAndComputedFromFoodRecords() {
        val days = demoDays(date)
        assertEquals(days, demoDays(date))
        assertEquals((29L downTo 0L).map { date.minusDays(it) }, days.map { it.date })
        assertTrue(days.any { it.meals.isEmpty() })
        assertTrue(days.any { it.meals.size == 1 })
        assertTrue(days.any { it.meals.isNotEmpty() && evaluate(it).totals.contains(null) })
        val today = days.last()
        assertFalse(today.closed)
        assertTrue(today.meals.sumOf { it.foods.size } in 6..9)
        val bar = evaluate(today).bar!!
        assertTrue(bar.high > bar.low)
        assertTrue(bar.open != bar.close)
    }

    @Test fun changingUnweightedMilkTeaOnlyUpdatesCalorieShareAndSettlement() {
        val original = demoDays(date).last()
        val tea = original.meals.last().foods.single()
        val edited = original.copy(meals = original.meals.dropLast(1) +
            Meal(3, listOf(tea.scaled(250.0))))
        val before = evaluate(original)
        val after = evaluate(edited)
        assertEquals(Bar(date, 82.1, 94.7, 82.1, 94.7), before.bar)
        assertEquals(before.bar, after.bar)
        assertEquals(0.276, tea.values.first()!! / before.totals.first()!!, 0.0005)
        assertEquals(0.160, tea.scaled(250.0).values.first()!! / after.totals.first()!!, 0.0005)
        val dinner = Meal(2, parseFoods("米饭200克、牛肉100克、西兰花150克"))
        fun settle(day: Day) = evaluate(day.copy(meals = day.meals + dinner, closed = true))
        assertEquals(100.0, settle(original).score!!, 1e-8)
        assertEquals(99.1, settle(edited).score!!, 1e-8)
    }
}
