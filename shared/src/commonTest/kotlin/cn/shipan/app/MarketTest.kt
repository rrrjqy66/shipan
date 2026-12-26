package cn.shipan.app

import kotlin.test.*
import kotlinx.serialization.json.*
import kotlin.math.abs

class MarketTest {
    private val now=LocalDate(2026,12,20)
    private fun record(date:LocalDate,ratio:Double=1.0)=Day(date,meals=listOf(
        Meal(0,listOf(Food("早餐",50.0,listOf(500.0,25.0,60.0,15.0)))),
        Meal(1,listOf(Food("午餐",100.0,listOf(690.0,34.0,80.0,22.0)))),
        Meal(2,listOf(Food("晚餐",150.0,listOf(760.0*ratio,40.0*ratio,90.0*ratio,23.0*ratio))))),closed=true)

    @Test fun oneYearIsDeterministicAndSeparatedFromRealNutrition() {
        val sim=simulationYear(now)
        assertEquals(366,sim.size)
        assertEquals(sim,simulationYear(now))
        assertEquals(365,sim.count {it.seeded && it.closed})
        val personal=MarketData(emptyList(),now,now,false)
        val test=MarketData(sim,now,now,true)
        assertEquals(0,personal.days.size)
        assertEquals(366,personal.daily(STATUS).size)
        assertEquals(0.0,personal.daily(STATUS).first().bar!!.open,0.0)
        assertEquals(personal.daily(STATUS).map {it.bar}.dropLast(1),test.daily(STATUS).map {it.bar}.dropLast(1))
        assertEquals(3000.0,personal.at(now,STATUS).held!!*40,0.001)
        assertNull(personal.at(now,STATUS).kcal)
        assertEquals(0.0,personal.at(now,STATUS).percent!!,0.0)
        assertTrue(test.at(now,STATUS).percent!!>0)
        assertTrue(test.at(now,1).percent!!<0)
        assertTrue(indices.map {test.at(now,it).close}.distinct().size==7)
    }

    @Test fun backfillPreservesPreviousEdits() {
        val old=extendedDemo(now).toMutableList()
        old[1]=record(old[1].date)
        val full=simulationYear(now,old)
        assertEquals(366,full.size)
        assertEquals(old,full.takeLast(old.size))
        assertEquals(full,simulationYear(now,full))
    }

    @Test fun movementIsBoundedAndHasAConsistentSign() {
        for(metric in indices) {
            for(i in 0..1000) {
                val parts=listOf(i/10.0,100.0,93.0,88.0)
                assertTrue(abs(marketRate(parts.average(),parts,metric))<=.10)
            }
            val perfect=marketReport(record(now),metric,75.0)
            assertTrue(perfect.score!!>75)
            assertTrue(75.0 in perfect.bar!!.low..perfect.bar.high)
            val tooMuch=marketReport(record(now,4.0),metric,75.0)
            assertTrue(tooMuch.score!!<75)
            assertTrue(tooMuch.score in tooMuch.bar!!.low..tooMuch.bar.high)
        }
    }

    @Test fun dailyExtremesStayInsideTheLimitAcrossSeedAndMeals() {
        val days=List(60) { record(now.minusDays(59L-it),listOf(1.0,4.0,.5)[it%3]) }
        val market=MarketData(days,now,days.first().date,false)
        for(metric in indices) {
            val daily=market.daily(metric)
            assertNull(daily.first().percent)
            for(q in daily.drop(1)) {
                val bar=q.bar!!
                assertTrue(bar.low<=minOf(bar.open,bar.close))
                assertTrue(bar.high>=maxOf(bar.open,bar.close))
                for(value in listOf(bar.low,bar.high)) {
                    assertTrue(abs(change(value,q.base)!!) <= 10.00000001)
                }
            }
            val rates=daily.takeLast(days.size).map { it.percent!! }
            assertTrue(rates.max()>1.35)
            assertTrue(rates.min() < -1.4)
        }
    }

    @Test fun incompleteAndQuietDaysDoNotMoveTheCloseOrMacd() {
        val history=listOf(record(now.minusDays(4)),record(now.minusDays(3),5.0).copy(closed=false))
        val market=MarketData(history,now,now,false)
        val series=market.series(STATUS,1,Day(now)).takeLast(5)
        assertEquals(1,series.count {it.bar!=null})
        for(q in series.drop(1)) {
            assertEquals(series.first().close,q.close)
            assertEquals(series.first().ma,q.ma)
            assertEquals(series.first().macd,q.macd,0.0)
            assertEquals(0.0,q.delta!!,0.0)
        }
    }

    @Test fun weeklyAndMonthlyUseFullDailyRangeAndFirstOpen() {
        val history=List(12){record(now.minusDays(11L-it),if(it%2==0) .45 else 1.0)}
        val market=MarketData(history,now,now,false)
        for(period in 2..3) {
            val daily=market.daily(STATUS).filter {it.date.bucket(period)==now.bucket(period)}
            val result=market.series(STATUS,period,history.last()).last()
            assertEquals(daily.first().bar!!.open,result.bar!!.open,1e-9)
            assertEquals(daily.last().close,result.close)
            assertEquals(daily.maxOf {it.bar!!.high},result.bar.high,0.0)
            assertEquals(daily.minOf {it.bar!!.low},result.bar.low,0.0)
            assertEquals(daily.sumOf {it.kcal!!},result.kcal!!,0.0)
        }
    }

    @Test fun editsRebuildOnceAndDailyPreviewIsNotCompounded() {
        val a=record(now.minusDays(1))
        val b=record(now).copy(closed=false)
        val first=MarketData(listOf(a,b),now,now,false)
        val revised=MarketData(listOf(record(a.date,4.0),b),now,now,false)
        assertTrue(revised.at(now,STATUS).close!!<first.at(now,STATUS).close!!)
        val before=first.at(a.date,STATUS).close!!
        assertEquals(before,first.at(now,STATUS).base!!,0.0)
        assertEquals(evaluate(b).project(before,STATUS),first.at(now,STATUS).close)
        assertEquals(first.at(now,STATUS).close,first.intraday(b,STATUS).last().close)
    }

    @Test fun deepSeekRequestAndStructuredResponse() {
        val json=deepRequest("JSON","米饭",true)
        assertEquals("deepseek-flash",json.getValue("model").jsonPrimitive.content)
        assertTrue(json.getValue("response_format").jsonObject.getValue("type").jsonPrimitive.content=="json_object")
        assertEquals("disabled",json.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertFalse(deepRequest("分析","周报",false).containsKey("response_format"))
        val content="""{"foods":[{"name":"米饭","grams":150,"kcal":174,"carbs":38.9,"fat":null}]}"""
        val body="""{"choices":[{"finish_reason":"stop","message":{"content":${JsonPrimitive(content)}}}]}"""
        val food=decodeFoods(reply(body),"DeepSeek").single()
        assertEquals(listOf(174.0,null,38.9,null),food.values)
        assertEquals(150.0,food.grams,0.0)
        assertTrue(runCatching {reply(body.replace("stop","length"))}.isFailure)
        assertTrue(runCatching {reply("""{"choices":[{"finish_reason":"stop","message":{"content":" "}}]}""")}.isFailure)
        assertTrue(runCatching {decodeFoods(content.replace("150","-150"),"AI")}.isFailure)
        val labelReq = photoRequest(MealInput.Photo("abc", label = true))
        val userText = labelReq.getValue("messages").jsonArray[1].jsonObject
            .getValue("content").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content
        assertTrue("营养成分表" in userText && "4.184" in userText)
    }

    @Test fun analysisSendsOnlyTheSummary() {
        val d=record(now)
        val mystery=d.copy(weight=73.49,meals=listOf(Meal(0,listOf(Food("私密菜名",0.0,listOf(111.0,null,null,null))))))
        val summary=reviewSummary(listOf(d,mystery),"月报","分析")
        assertFalse("私密菜名" in summary)
        assertFalse("73.49" in summary)
        assertTrue("蛋白质均值 99.0 g，有效1天" in summary)
    }
}
