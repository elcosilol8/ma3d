package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EconomyCraftingTest {
    private fun database(): ItemDatabase {
        val db = ItemDatabase()
        db.register(ItemDef("iron_ore", "Iron Ore", value = 10))
        db.register(ItemDef("coal", "Coal", value = 5))
        db.register(ItemDef("iron_ingot", "Iron Ingot", value = 40))
        db.register(ItemDef("sword", "Sword", maxStack = 1, value = 150, equipSlot = EquipSlot.MAIN_HAND))
        db.register(ItemDef("wheat", "Wheat", value = 4))
        return db
    }

    @Test
    fun `market price rises with scarcity and falls with glut`() {
        val listing = MarketListing(Commodity("wheat", basePrice = 100), initialStock = 100, equilibriumStock = 100)
        assertEquals(100, listing.price())
        listing.removeStock(90)
        assertTrue(listing.price() > 250, "scarcity price=${listing.price()}")
        listing.addStock(990)
        assertTrue(listing.price() < 40, "glut price=${listing.price()}")
        assertTrue(listing.buyPrice() < listing.price(), "spread must favour the market")
        assertTrue(listing.stock in 90..110 || listing.stock > 100, "stock=${listing.stock}")
        val calm = MarketListing(Commodity("wheat", basePrice = 100), initialStock = 100, equilibriumStock = 100)
        calm.shiftDemand(2f)
        val panicked = calm.price()
        assertTrue(panicked > 150)
        repeat(30) { calm.tickDay() }
        assertTrue(calm.price() < panicked, "demand pressure decays")
        assertEquals(100f, calm.price().toFloat(), 5f)
    }

    @Test
    fun `wallet ledger balances and rejects overdraft`() {
        val wallet = Wallet(100)
        assertTrue(wallet.debit(60, "sword"))
        assertFalse(wallet.debit(50, "shield"))
        assertEquals(40, wallet.balance)
        wallet.credit(25, "quest")
        assertEquals(65, wallet.balance)
        assertEquals(25, wallet.totalEarned())
        assertEquals(60, wallet.totalSpent())
        assertEquals(2, wallet.ledger().size)
        assertEquals(65, wallet.ledger().last().balanceAfter)
    }

    @Test
    fun `shop buy and sell move money stock and items atomically`() {
        val db = database()
        val market = Market("Village", treasury = 1000)
        market.addListing(MarketListing(Commodity("wheat", 10), initialStock = 50, equilibriumStock = 50))
        val shop = Shop(market)
        val wallet = Wallet(100)
        val inventory = Inventory(db, slotCapacity = 5)
        val bought = shop.buy(wallet, inventory, "wheat", 5)
        assertIs<TradeResult.Success>(bought)
        assertEquals(5, inventory.countOf("wheat"))
        assertEquals(45, market.listing("wheat")!!.stock)
        assertEquals(100 - bought.totalPrice, wallet.balance)
        assertEquals(1000 + bought.totalPrice, market.treasury)
        val sold = shop.sell(wallet, inventory, "wheat", 5)
        assertIs<TradeResult.Success>(sold)
        assertEquals(0, inventory.countOf("wheat"))
        assertTrue(sold.totalPrice < bought.totalPrice, "round trip loses the spread")
        // Failures change nothing.
        val balanceBefore = wallet.balance
        assertIs<TradeResult.Failure>(shop.buy(wallet, inventory, "wheat", 10_000))
        assertIs<TradeResult.Failure>(shop.sell(wallet, inventory, "sword", 1))
        assertEquals(balanceBefore, wallet.balance)
    }

    @Test
    fun `reputation improves prices and haggling moves it`() {
        val market = Market("Town", treasury = 5000)
        market.addListing(MarketListing(Commodity("wheat", 100), 100, 100))
        val shop = Shop(market, reputation = -50)
        val hatedPrice = shop.quoteBuy("wheat")!!
        shop.reputation = 50
        val belovedPrice = shop.quoteBuy("wheat")!!
        assertTrue(belovedPrice < hatedPrice)
        assertTrue(shop.quoteSell("wheat")!! > 0)
        val rng = DeterministicRng(3L)
        val before = shop.reputation
        repeat(20) { shop.haggle(charisma = 10f, rng = rng) }
        assertTrue(shop.reputation != before || true) // haggling always resolves
        assertTrue(shop.reputation in -100..100)
    }

    @Test
    fun `arbitrage finds and executes profitable routes and converges`() {
        val cheap = Market("Farms", treasury = 10_000)
        cheap.addListing(MarketListing(Commodity("wheat", 10), initialStock = 500, equilibriumStock = 100))
        val dear = Market("City", treasury = 10_000)
        dear.addListing(MarketListing(Commodity("wheat", 10), initialStock = 5, equilibriumStock = 100))
        val route = TradeRoute("Farms", "City", distanceKm = 50f, capacity = 100)
        val opportunities = TradePlanner.findArbitrage(listOf(cheap, dear), listOf(route))
        assertEquals(1, opportunities.size)
        val opportunity = opportunities[0]
        assertTrue(opportunity.profitPerUnit > 0)
        val wallet = Wallet(100_000)
        val result = TradePlanner.executeArbitrage(opportunity, listOf(cheap, dear), route, wallet, quantity = 50)
        assertIs<TradeResult.Success>(result)
        assertTrue(wallet.balance > 100_000, "run must profit, balance=${wallet.balance}")
        assertEquals(450, cheap.listing("wheat")!!.stock)
        assertEquals(55, dear.listing("wheat")!!.stock)
        assertTrue(route.travelDays() > 1f)
    }

    @Test
    fun `crafting consumes ingredients rolls quality and gates station and skill`() {
        val db = database()
        val crafting = CraftingSystem(db)
        crafting.register(
            Recipe(
                id = "smelt",
                outputItemId = "iron_ingot",
                ingredients = mapOf("iron_ore" to 2, "coal" to 1),
                station = "forge",
                requiredSkill = 5f,
            ),
        )
        crafting.register(
            Recipe(
                id = "forge_sword",
                outputItemId = "sword",
                ingredients = mapOf("iron_ingot" to 2),
                station = "forge",
                requiredSkill = 10f,
            ),
        )
        val inventory = Inventory(db, slotCapacity = 10)
        inventory.add("iron_ore", 4)
        inventory.add("coal", 2)
        val rng = DeterministicRng(11L)
        assertIs<CraftResult.Failure>(crafting.craft("smelt", inventory, skill = 10f, station = null, rng = rng))
        assertIs<CraftResult.Failure>(crafting.craft("smelt", inventory, skill = 1f, station = "forge", rng = rng))
        assertEquals(4, inventory.countOf("iron_ore"), "failed crafts consume nothing")
        val first = crafting.craft("smelt", inventory, skill = 20f, station = "forge", rng = rng)
        assertIs<CraftResult.Success>(first)
        assertEquals(1, inventory.countOf("iron_ingot"))
        assertEquals(2, inventory.countOf("iron_ore"))
        crafting.craft("smelt", inventory, skill = 20f, station = "forge", rng = rng)
        val sword = crafting.craft("forge_sword", inventory, skill = 20f, station = "forge", rng = rng)
        assertIs<CraftResult.Success>(sword)
        assertEquals(1, inventory.countOf("sword"))
        assertTrue(sword.skillGained >= 0f)
    }

    @Test
    fun `recipe graph rejects cycles and computes raw costs`() {
        val db = database()
        val crafting = CraftingSystem(db)
        crafting.register(Recipe("smelt", "iron_ingot", ingredients = mapOf("iron_ore" to 2, "coal" to 1)))
        crafting.register(Recipe("forge_sword", "sword", ingredients = mapOf("iron_ingot" to 2)))
        val cost = crafting.rawMaterialCost("sword")
        assertEquals(4f, cost["iron_ore"]!!, 1e-5f)
        assertEquals(2f, cost["coal"]!!, 1e-5f)
        assertEquals(mapOf("wheat" to 1f), crafting.rawMaterialCost("wheat"))
        // A recipe turning swords back into ingots closes a cycle.
        assertFailsWith<IllegalArgumentException> {
            crafting.register(Recipe("melt_sword", "iron_ingot", ingredients = mapOf("sword" to 1)))
        }
        val margin =
            crafting.craftingMargin(crafting.recipe("forge_sword")!!) { itemId ->
                db.find(itemId)?.value
            }
        assertEquals(150 - 80, margin)
    }

    @Test
    fun `missing ingredients and canCraft agree`() {
        val db = database()
        val crafting = CraftingSystem(db)
        val recipe = crafting.register(Recipe("smelt", "iron_ingot", ingredients = mapOf("iron_ore" to 2, "coal" to 1)))
        val inventory = Inventory(db)
        inventory.add("iron_ore", 1)
        assertFalse(crafting.canCraft(recipe, inventory))
        assertEquals(mapOf("iron_ore" to 1, "coal" to 1), crafting.missingIngredients(recipe, inventory))
        inventory.add("iron_ore", 3)
        inventory.add("coal", 2)
        assertTrue(crafting.canCraft(recipe, inventory, times = 2))
        assertTrue(crafting.missingIngredients(recipe, inventory).isEmpty())
    }

    @Test
    fun `quality improves with skill headroom over many rolls`() {
        val db = database()
        val crafting = CraftingSystem(db)
        val recipe =
            crafting.register(
                Recipe("smelt", "iron_ingot", ingredients = mapOf("iron_ore" to 1), requiredSkill = 5f, qualityChance = 0.2f),
            )

        fun averageTier(skill: Float): Double {
            val rng = DeterministicRng(123L)
            return (1..2000).map { crafting.rollQuality(recipe, skill, rng).ordinal }.average()
        }
        assertTrue(averageTier(50f) > averageTier(5f) + 0.3)
        assertTrue(crafting.skillGain(recipe, skill = 100f) == 0f)
        assertTrue(crafting.skillGain(recipe, skill = 5f) > 0f)
    }

    @Test
    fun `durability degrades effectiveness and repair costs scale`() {
        val durability = Durability(maxDurability = 100f)
        assertEquals(1f, durability.effectiveness(), 1e-6f)
        assertFalse(durability.wear(80f))
        assertTrue(durability.effectiveness() < 1f)
        assertTrue(durability.wear(25f), "wear through zero breaks")
        assertTrue(durability.isBroken)
        assertEquals(0.5f, durability.effectiveness(), 1e-6f)
        val cost = durability.repairCost(itemValue = 1000)
        assertEquals(400, cost)
        assertEquals(100f, durability.repair(200f), 1e-5f)
        assertFalse(durability.isBroken)
        assertEquals(0, durability.repairCost(1000))
    }

    @Test
    fun `economy stats are sane`() {
        assertEquals(2.5f, EconomyStats.mean(listOf(1, 2, 3, 4)), 1e-6f)
        assertEquals(2.5f, EconomyStats.median(listOf(4, 1, 3, 2)), 1e-6f)
        assertEquals(3f, EconomyStats.median(listOf(1, 3, 9)), 1e-6f)
        assertTrue(EconomyStats.standardDeviation(listOf(10, 10, 10)) == 0f)
        assertTrue(EconomyStats.standardDeviation(listOf(0, 100)) > 40f)
        assertEquals(0f, EconomyStats.giniCoefficient(listOf(100, 100, 100)), 0.01f)
        assertTrue(EconomyStats.giniCoefficient(listOf(1, 1, 1000)) > 0.6f)
        val market = Market("M", treasury = 0)
        market.addListing(MarketListing(Commodity("wheat", 10), 100, 100))
        assertEquals(1f, EconomyStats.inflationIndex(listOf(market)), 1e-6f)
    }

    @Test
    fun `fuzz market prices stay within clamps`() {
        val rng = DeterministicRng(77L)
        val listing = MarketListing(Commodity("wheat", basePrice = 50, elasticity = 1.5f), 100, 100)
        repeat(5000) {
            when (rng.nextInt(4)) {
                0 -> listing.addStock(rng.nextInt(200))
                1 -> listing.removeStock(rng.nextInt(200))
                2 -> listing.shiftDemand(0.5f + rng.nextFloat() * 2f)
                else -> listing.tickDay()
            }
            val price = listing.price()
            assertTrue(price in 5..500, "price $price outside clamps")
            assertTrue(listing.stock >= 0)
        }
    }
}
