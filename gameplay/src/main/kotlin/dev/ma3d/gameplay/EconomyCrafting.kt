package dev.ma3d.gameplay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Economy and crafting: dynamic market prices from supply/demand, shops with
 * haggling and reputation, trade routes with arbitrage detection, and a
 * crafting system with recipe graphs, quality rolls, durability and
 * workstations. Money is integer copper everywhere; prices are computed in
 * float and rounded once at transaction time, so ledgers always balance.
 */

/** A tradable commodity with a reference (equilibrium) price. */
public data class Commodity(
    public val itemId: String,
    /** Price in copper when supply equals demand. */
    public val basePrice: Int,
    /** How strongly price reacts to imbalance (0 = fixed price). */
    public val elasticity: Float = 0.6f,
    public val perishableDays: Int? = null,
) {
    init {
        require(itemId.isNotBlank()) { "commodity itemId must not be blank" }
        require(basePrice > 0) { "basePrice must be > 0" }
        require(elasticity in 0f..2f) { "elasticity must be in [0, 2]" }
        require(perishableDays == null || perishableDays > 0) { "perishableDays must be > 0" }
    }
}

/** Supply/demand state of one commodity in one market. */
public class MarketListing(
    public val commodity: Commodity,
    initialStock: Int,
    /** Stock level the market considers normal. */
    public val equilibriumStock: Int,
) {
    init {
        require(initialStock >= 0) { "initialStock must be >= 0" }
        require(equilibriumStock > 0) { "equilibriumStock must be > 0" }
    }

    public var stock: Int = initialStock
        private set

    /** Demand pressure multiplier: >1 = shortage panic, <1 = glut. */
    public var demandPressure: Float = 1f
        private set

    /** Price history (oldest first), capped, for charts and trend logic. */
    private val priceHistory = mutableListOf<Int>()

    /**
     * Current unit price: base * (equilibrium/stock)^elasticity * demand,
     * clamped to [10%, 1000%] of base so markets never go absurd.
     */
    public fun price(): Int {
        val stockRatio = equilibriumStock.toFloat() / max(1, stock).toFloat()
        val factor = stockRatio.pow(commodity.elasticity) * demandPressure
        val clamped = factor.coerceIn(0.1f, 10f)
        return max(1, (commodity.basePrice * clamped).roundToInt())
    }

    /** Price the market pays when buying from the player (spread applied). */
    public fun buyPrice(spread: Float = DEFAULT_SPREAD): Int {
        require(spread in 0f..0.9f) { "spread must be in [0, 0.9]" }
        return max(1, (price() * (1f - spread)).roundToInt())
    }

    /** Adds stock (player sells / caravan arrives). Returns new price. */
    public fun addStock(quantity: Int): Int {
        require(quantity >= 0) { "quantity must be >= 0" }
        stock += quantity
        recordPrice()
        return price()
    }

    /** Removes stock if available. Returns units actually removed. */
    public fun removeStock(quantity: Int): Int {
        require(quantity >= 0) { "quantity must be >= 0" }
        val removed = min(quantity, stock)
        stock -= removed
        recordPrice()
        return removed
    }

    /** Shifts demand (war, festival, famine) by a multiplier. */
    public fun shiftDemand(multiplier: Float) {
        require(multiplier > 0f) { "demand multiplier must be > 0" }
        demandPressure = (demandPressure * multiplier).coerceIn(0.2f, 5f)
        recordPrice()
    }

    /**
     * One day of market drift: stock mean-reverts toward equilibrium
     * (production/consumption) and demand pressure decays toward 1.
     */
    public fun tickDay(productionRate: Float = 0.1f) {
        require(productionRate in 0f..1f) { "productionRate must be in [0, 1]" }
        val drift = ((equilibriumStock - stock) * productionRate).roundToInt()
        stock = max(0, stock + drift)
        demandPressure += (1f - demandPressure) * 0.15f
        recordPrice()
    }

    public fun priceHistory(): List<Int> = priceHistory.toList()

    /** Relative price change over the recorded history (-0.5 = halved). */
    public fun priceTrend(): Float {
        if (priceHistory.size < 2) return 0f
        val first = priceHistory.first().toFloat()
        if (first <= 0f) return 0f
        return (priceHistory.last() - first) / first
    }

    private fun recordPrice() {
        priceHistory += price()
        while (priceHistory.size > MAX_HISTORY) priceHistory.removeAt(0)
    }

    public companion object {
        public const val DEFAULT_SPREAD: Float = 0.25f
        public const val MAX_HISTORY: Int = 90
    }
}

/** A market: named listings plus a treasury that bounds total payouts. */
public class Market(
    public val name: String,
    public var treasury: Int,
) {
    init {
        require(name.isNotBlank()) { "market name must not be blank" }
        require(treasury >= 0) { "treasury must be >= 0" }
    }

    private val listings = LinkedHashMap<String, MarketListing>()

    public fun addListing(listing: MarketListing): MarketListing {
        listings[listing.commodity.itemId] = listing
        return listing
    }

    public fun listing(itemId: String): MarketListing? = listings[itemId]

    public fun listings(): List<MarketListing> = listings.values.toList()

    public fun priceOf(itemId: String): Int? = listings[itemId]?.price()

    public fun tickDay() {
        for (listing in listings.values) listing.tickDay()
    }

    /** Cheapest and most expensive listings relative to base price. */
    public fun bestDeals(limit: Int = 3): List<MarketListing> =
        listings.values
            .sortedBy { it.price().toFloat() / it.commodity.basePrice }
            .take(limit)

    public fun scarcest(limit: Int = 3): List<MarketListing> =
        listings.values
            .sortedByDescending { it.price().toFloat() / it.commodity.basePrice }
            .take(limit)
}

/** A wallet with an auditable transaction ledger. */
public class Wallet(
    initialBalance: Int = 0,
) {
    init {
        require(initialBalance >= 0) { "initialBalance must be >= 0" }
    }

    public var balance: Int = initialBalance
        private set

    public data class Transaction(
        public val amount: Int,
        public val reason: String,
        public val balanceAfter: Int,
    )

    private val ledger = mutableListOf<Transaction>()

    public fun canAfford(amount: Int): Boolean = amount >= 0 && balance >= amount

    /** Credits [amount]; returns the new balance. */
    public fun credit(
        amount: Int,
        reason: String,
    ): Int {
        require(amount >= 0) { "credit amount must be >= 0" }
        balance += amount
        ledger += Transaction(amount, reason, balance)
        return balance
    }

    /** Debits [amount] if affordable; returns false (no change) otherwise. */
    public fun debit(
        amount: Int,
        reason: String,
    ): Boolean {
        require(amount >= 0) { "debit amount must be >= 0" }
        if (balance < amount) return false
        balance -= amount
        ledger += Transaction(-amount, reason, balance)
        return true
    }

    public fun ledger(): List<Transaction> = ledger.toList()

    public fun totalEarned(): Int = ledger.filter { it.amount > 0 }.sumOf { it.amount }

    public fun totalSpent(): Int = -ledger.filter { it.amount < 0 }.sumOf { it.amount }
}

/** Outcome of a buy/sell attempt. */
public sealed interface TradeResult {
    public data class Success(
        public val itemId: String,
        public val quantity: Int,
        public val totalPrice: Int,
        public val unitPrice: Int,
    ) : TradeResult

    public data class Failure(
        public val reason: String,
    ) : TradeResult
}

/**
 * A shop front over a [Market]: reputation discounts, haggling minigame
 * state, and buy/sell that moves stock, treasury and wallet together —
 * either the whole trade happens or nothing does.
 */
public class Shop(
    public val market: Market,
    /** -100 (hated) .. 100 (beloved). */
    public var reputation: Int = 0,
    public val spread: Float = MarketListing.DEFAULT_SPREAD,
) {
    init {
        require(reputation in -100..100) { "reputation must be in [-100, 100]" }
        require(spread in 0f..0.9f) { "spread must be in [0, 0.9]" }
    }

    /** Price multiplier from reputation: beloved customers pay less. */
    public fun reputationFactor(): Float = 1f - reputation * 0.002f

    /** Unit price the player pays to buy [itemId], or null if not stocked. */
    public fun quoteBuy(itemId: String): Int? {
        val listing = market.listing(itemId) ?: return null
        if (listing.stock <= 0) return null
        return max(1, (listing.price() * reputationFactor()).roundToInt())
    }

    /** Unit price the player receives when selling [itemId]. */
    public fun quoteSell(itemId: String): Int? {
        val listing = market.listing(itemId) ?: return null
        return max(1, (listing.buyPrice(spread) / reputationFactor()).roundToInt())
    }

    public fun buy(
        wallet: Wallet,
        inventory: Inventory,
        itemId: String,
        quantity: Int,
    ): TradeResult {
        require(quantity > 0) { "quantity must be > 0" }
        val listing = market.listing(itemId) ?: return TradeResult.Failure("not stocked: $itemId")
        if (listing.stock < quantity) return TradeResult.Failure("only ${listing.stock} in stock")
        val unitPrice = quoteBuy(itemId)!!
        val total = unitPrice * quantity
        if (!wallet.canAfford(total)) return TradeResult.Failure("cannot afford $total")
        // Check inventory capacity before moving any money (add returns
        // the amount actually placed).
        val added = inventory.add(itemId, quantity)
        if (added < quantity) {
            if (added > 0) inventory.remove(itemId, added)
            return TradeResult.Failure("inventory full")
        }
        check(wallet.debit(total, "buy $quantity x $itemId @ ${market.name}")) { "wallet debit failed after check" }
        listing.removeStock(quantity)
        market.treasury += total
        return TradeResult.Success(itemId, quantity, total, unitPrice)
    }

    public fun sell(
        wallet: Wallet,
        inventory: Inventory,
        itemId: String,
        quantity: Int,
    ): TradeResult {
        require(quantity > 0) { "quantity must be > 0" }
        val listing = market.listing(itemId) ?: return TradeResult.Failure("no buyer for: $itemId")
        if (inventory.countOf(itemId) < quantity) return TradeResult.Failure("not enough $itemId to sell")
        val unitPrice = quoteSell(itemId)!!
        val total = unitPrice * quantity
        if (market.treasury < total) return TradeResult.Failure("market treasury exhausted")
        check(inventory.remove(itemId, quantity) == quantity) { "inventory remove failed after check" }
        listing.addStock(quantity)
        market.treasury -= total
        wallet.credit(total, "sell $quantity x $itemId @ ${market.name}")
        return TradeResult.Success(itemId, quantity, total, unitPrice)
    }

    /**
     * One haggle attempt: success chance from charisma vs shop stubbornness.
     * Success improves reputation (better prices), failure worsens it a
     * little; repeated failures in a day are the caller's to rate-limit.
     */
    public fun haggle(
        charisma: Float,
        rng: DeterministicRng,
    ): Boolean {
        require(charisma.isFinite()) { "charisma must be finite" }
        val chance = (0.35f + charisma * 0.03f).coerceIn(0.05f, 0.9f)
        val success = rng.chance(chance)
        reputation = (reputation + if (success) 3 else -2).coerceIn(-100, 100)
        return success
    }
}

/** A route between two markets: distance drives travel time and spoilage. */
public data class TradeRoute(
    public val fromMarket: String,
    public val toMarket: String,
    public val distanceKm: Float,
    /** Caravan capacity in units. */
    public val capacity: Int,
    /** Transport cost per unit per km, copper. */
    public val costPerUnitKm: Float = 0.01f,
) {
    init {
        require(distanceKm > 0f) { "distanceKm must be > 0" }
        require(capacity > 0) { "capacity must be > 0" }
        require(costPerUnitKm >= 0f) { "costPerUnitKm must be >= 0" }
    }

    public fun transportCost(quantity: Int): Int = (quantity * distanceKm * costPerUnitKm).roundToInt()

    /** Days of travel at caravan speed. */
    public fun travelDays(speedKmPerDay: Float = 30f): Float {
        require(speedKmPerDay > 0f) { "speed must be > 0" }
        return distanceKm / speedKmPerDay
    }
}

/** An arbitrage opportunity between two markets for one commodity. */
public data class ArbitrageOpportunity(
    public val itemId: String,
    public val buyMarket: String,
    public val sellMarket: String,
    public val buyPrice: Int,
    public val sellPrice: Int,
    public val transportCostPerUnit: Int,
    public val profitPerUnit: Int,
    public val maxQuantity: Int,
) {
    public val totalProfit: Int get() = profitPerUnit * maxQuantity
}

/** Finds profitable trade runs across markets. */
public object TradePlanner {
    public fun findArbitrage(
        markets: List<Market>,
        routes: List<TradeRoute>,
        minProfitPerUnit: Int = 1,
    ): List<ArbitrageOpportunity> {
        val byName = markets.associateBy { it.name }
        val opportunities = mutableListOf<ArbitrageOpportunity>()
        for (route in routes) {
            val from = byName[route.fromMarket] ?: continue
            val to = byName[route.toMarket] ?: continue
            for (listing in from.listings()) {
                val destination = to.listing(listing.commodity.itemId) ?: continue
                if (listing.stock <= 0) continue
                val buyPrice = listing.price()
                val sellPrice = destination.buyPrice()
                val transport = route.transportCost(1)
                val profit = sellPrice - buyPrice - transport
                if (profit >= minProfitPerUnit) {
                    opportunities +=
                        ArbitrageOpportunity(
                            itemId = listing.commodity.itemId,
                            buyMarket = from.name,
                            sellMarket = to.name,
                            buyPrice = buyPrice,
                            sellPrice = sellPrice,
                            transportCostPerUnit = transport,
                            profitPerUnit = profit,
                            maxQuantity = min(listing.stock, route.capacity),
                        )
                }
            }
        }
        return opportunities.sortedByDescending { it.totalProfit }
    }

    /**
     * Executes an arbitrage run against live markets and a wallet: buys,
     * pays transport, sells. Stock movements shift prices, so repeated runs
     * naturally converge — the market corrects itself.
     */
    public fun executeArbitrage(
        opportunity: ArbitrageOpportunity,
        markets: List<Market>,
        route: TradeRoute,
        wallet: Wallet,
        quantity: Int = opportunity.maxQuantity,
    ): TradeResult {
        require(quantity > 0) { "quantity must be > 0" }
        val byName = markets.associateBy { it.name }
        val from = byName[opportunity.buyMarket] ?: return TradeResult.Failure("unknown market")
        val to = byName[opportunity.sellMarket] ?: return TradeResult.Failure("unknown market")
        val source = from.listing(opportunity.itemId) ?: return TradeResult.Failure("not stocked")
        val destination = to.listing(opportunity.itemId) ?: return TradeResult.Failure("no buyer")
        val units = min(quantity, min(source.stock, route.capacity))
        if (units <= 0) return TradeResult.Failure("nothing to move")
        val buyTotal = source.price() * units
        val transport = route.transportCost(units)
        if (!wallet.canAfford(buyTotal + transport)) return TradeResult.Failure("cannot afford run")
        check(wallet.debit(buyTotal + transport, "arbitrage ${opportunity.itemId}"))
        source.removeStock(units)
        from.treasury += buyTotal
        val sellTotal = destination.buyPrice() * units
        val paid = min(sellTotal, to.treasury)
        destination.addStock(units)
        to.treasury -= paid
        wallet.credit(paid, "arbitrage sale ${opportunity.itemId}")
        return TradeResult.Success(opportunity.itemId, units, paid - buyTotal - transport, paid / units)
    }
}

/** Crafting quality tiers; multiplier applies to output stats/value. */
public enum class CraftQuality(
    public val statMultiplier: Float,
    public val valueMultiplier: Float,
) {
    POOR(0.8f, 0.6f),
    NORMAL(1f, 1f),
    FINE(1.15f, 1.5f),
    MASTERWORK(1.35f, 2.5f),
    LEGENDARY(1.6f, 5f),
}

/** A crafting recipe: ingredients -> output, gated by station and skill. */
public data class Recipe(
    public val id: String,
    public val outputItemId: String,
    public val outputCount: Int = 1,
    /** itemId -> quantity consumed. */
    public val ingredients: Map<String, Int>,
    /** Required workstation tag, null = craft anywhere. */
    public val station: String? = null,
    public val requiredSkill: Float = 0f,
    public val craftSeconds: Float = 1f,
    /** Base chance of a quality upgrade step. */
    public val qualityChance: Float = 0.1f,
) {
    init {
        require(id.isNotBlank() && outputItemId.isNotBlank()) { "recipe ids must not be blank" }
        require(outputCount > 0) { "outputCount must be > 0" }
        require(ingredients.isNotEmpty()) { "recipe needs ingredients" }
        require(ingredients.values.all { it > 0 }) { "ingredient quantities must be > 0" }
        require(requiredSkill >= 0f && craftSeconds > 0f) { "skill/time invalid" }
        require(qualityChance in 0f..1f) { "qualityChance must be in [0, 1]" }
    }
}

/** Result of one craft attempt. */
public sealed interface CraftResult {
    public data class Success(
        public val recipeId: String,
        public val outputItemId: String,
        public val outputCount: Int,
        public val quality: CraftQuality,
        public val skillGained: Float,
    ) : CraftResult

    public data class Failure(
        public val reason: String,
    ) : CraftResult
}

/**
 * Recipe book + crafting execution. Validates the recipe graph (unknown
 * ingredients, cycles) at registration, checks station/skill/materials
 * before consuming anything, and rolls quality from skill vs requirement.
 */
public class CraftingSystem(
    public val database: ItemDatabase,
) {
    private val recipes = LinkedHashMap<String, Recipe>()

    public fun register(recipe: Recipe): Recipe {
        require(database.find(recipe.outputItemId) != null) {
            "recipe output ${recipe.outputItemId} not in item database"
        }
        for (ingredient in recipe.ingredients.keys) {
            require(database.find(ingredient) != null) { "recipe ingredient $ingredient not in item database" }
        }
        recipes[recipe.id] = recipe
        val cycle = findCycle()
        if (cycle != null) {
            recipes.remove(recipe.id)
            throw IllegalArgumentException("recipe graph cycle: ${cycle.joinToString(" -> ")}")
        }
        return recipe
    }

    public fun recipe(id: String): Recipe? = recipes[id]

    public fun recipes(): List<Recipe> = recipes.values.toList()

    public fun recipesFor(outputItemId: String): List<Recipe> = recipes.values.filter { it.outputItemId == outputItemId }

    public fun recipesAtStation(station: String?): List<Recipe> = recipes.values.filter { it.station == station || it.station == null }

    /** True when [inventory] holds every ingredient for [times] crafts. */
    public fun canCraft(
        recipe: Recipe,
        inventory: Inventory,
        times: Int = 1,
    ): Boolean {
        require(times > 0) { "times must be > 0" }
        return recipe.ingredients.all { (itemId, quantity) ->
            inventory.countOf(itemId) >= quantity * times
        }
    }

    /** Missing ingredients for one craft: itemId -> shortfall. */
    public fun missingIngredients(
        recipe: Recipe,
        inventory: Inventory,
    ): Map<String, Int> =
        recipe.ingredients
            .mapValues { (itemId, quantity) -> max(0, quantity - inventory.countOf(itemId)) }
            .filterValues { it > 0 }

    /**
     * Total raw-material cost of an item through the recipe graph (recursive,
     * memoised): what it ultimately takes to make one unit from scratch.
     * Items with no recipe cost themselves.
     */
    public fun rawMaterialCost(itemId: String): Map<String, Float> {
        val memo = HashMap<String, Map<String, Float>>()

        fun cost(
            id: String,
            visiting: Set<String>,
        ): Map<String, Float> {
            memo[id]?.let { return it }
            val recipe = recipesFor(id).firstOrNull()
            if (recipe == null || id in visiting) return mapOf(id to 1f)
            val total = mutableMapOf<String, Float>()
            for ((ingredient, quantity) in recipe.ingredients) {
                val sub = cost(ingredient, visiting + id)
                for ((raw, amount) in sub) {
                    total[raw] = (total[raw] ?: 0f) + amount * quantity / recipe.outputCount
                }
            }
            memo[id] = total
            return total
        }
        return cost(itemId, emptySet())
    }

    /** Copper value of crafting [recipe] output vs buying ingredients. */
    public fun craftingMargin(
        recipe: Recipe,
        priceOf: (String) -> Int?,
    ): Int? {
        val outputPrice = priceOf(recipe.outputItemId) ?: return null
        var ingredientCost = 0
        for ((itemId, quantity) in recipe.ingredients) {
            val price = priceOf(itemId) ?: return null
            ingredientCost += price * quantity
        }
        return outputPrice * recipe.outputCount - ingredientCost
    }

    /**
     * Attempts one craft. Consumes ingredients only on success; quality
     * rolls upgrade steps with probability from skill headroom.
     */
    public fun craft(
        recipeId: String,
        inventory: Inventory,
        skill: Float,
        station: String?,
        rng: DeterministicRng,
    ): CraftResult {
        val recipe = recipes[recipeId] ?: return CraftResult.Failure("unknown recipe: $recipeId")
        if (recipe.station != null && recipe.station != station) {
            return CraftResult.Failure("requires station: ${recipe.station}")
        }
        if (skill < recipe.requiredSkill) {
            return CraftResult.Failure("requires skill ${recipe.requiredSkill}, have $skill")
        }
        val missing = missingIngredients(recipe, inventory)
        if (missing.isNotEmpty()) {
            return CraftResult.Failure("missing: ${missing.entries.joinToString { "${it.key} x${it.value}" }}")
        }
        for ((itemId, quantity) in recipe.ingredients) {
            check(inventory.remove(itemId, quantity) == quantity) { "ingredient removal failed" }
        }
        val added = inventory.add(recipe.outputItemId, recipe.outputCount)
        if (added < recipe.outputCount) {
            // Refund ingredients: crafting must never eat materials.
            if (added > 0) inventory.remove(recipe.outputItemId, added)
            for ((itemId, quantity) in recipe.ingredients) {
                inventory.add(itemId, quantity)
            }
            return CraftResult.Failure("inventory full for output")
        }
        val quality = rollQuality(recipe, skill, rng)
        val skillGained = skillGain(recipe, skill)
        return CraftResult.Success(recipe.id, recipe.outputItemId, recipe.outputCount, quality, skillGained)
    }

    /** Quality roll: each tier upgrade is an independent chance check. */
    public fun rollQuality(
        recipe: Recipe,
        skill: Float,
        rng: DeterministicRng,
    ): CraftQuality {
        val headroom = max(0f, skill - recipe.requiredSkill)
        var chance = (recipe.qualityChance + headroom * 0.01f).coerceIn(0f, 0.95f)
        var tier = CraftQuality.NORMAL
        // Poor result when far below the skill the recipe expects... but
        // craft() already gates requiredSkill, so poor comes from bad luck
        // at low headroom.
        if (headroom < 1f && rng.chance(0.1f)) return CraftQuality.POOR
        val tiers = CraftQuality.entries
        while (tier.ordinal < tiers.size - 1 && rng.chance(chance)) {
            tier = tiers[tier.ordinal + 1]
            chance *= 0.5f
        }
        return tier
    }

    /** Diminishing skill gain: trivial recipes teach nothing. */
    public fun skillGain(
        recipe: Recipe,
        skill: Float,
    ): Float {
        val gap = recipe.requiredSkill + 5f - skill
        if (gap <= 0f) return 0f
        return min(1f, gap / 10f)
    }

    private fun findCycle(): List<String>? {
        // Edge output -> ingredient when the ingredient is itself craftable.
        val craftable = recipes.values.map { it.outputItemId }.toSet()
        val edges = HashMap<String, List<String>>()
        for (recipe in recipes.values) {
            edges[recipe.outputItemId] = recipe.ingredients.keys.filter { it in craftable }
        }
        val state = HashMap<String, Int>() // 0 unvisited, 1 in stack, 2 done
        val stack = mutableListOf<String>()

        fun visit(node: String): List<String>? {
            state[node] = 1
            stack += node
            for (next in edges[node].orEmpty()) {
                when (state[next] ?: 0) {
                    1 -> return stack.dropWhile { it != next } + next
                    0 -> visit(next)?.let { return it }
                }
            }
            stack.removeAt(stack.size - 1)
            state[node] = 2
            return null
        }
        for (node in edges.keys) {
            if ((state[node] ?: 0) == 0) visit(node)?.let { return it }
        }
        return null
    }
}

/** Durability of a crafted/equipped item instance. */
public class Durability(
    public val maxDurability: Float,
    initial: Float = maxDurability,
) {
    init {
        require(maxDurability > 0f) { "maxDurability must be > 0" }
        require(initial in 0f..maxDurability) { "initial durability out of range" }
    }

    public var current: Float = initial
        private set

    public val fraction: Float get() = current / maxDurability
    public val isBroken: Boolean get() = current <= 0f

    /** Stat effectiveness: full until 25%, then degrades to 50% at broken. */
    public fun effectiveness(): Float =
        when {
            fraction >= 0.25f -> 1f
            fraction <= 0f -> 0.5f
            else -> 0.5f + fraction * 2f
        }

    /** Applies wear; returns true when this wear broke the item. */
    public fun wear(amount: Float): Boolean {
        require(amount >= 0f) { "wear amount must be >= 0" }
        val wasBroken = isBroken
        current = max(0f, current - amount)
        return !wasBroken && isBroken
    }

    /** Repairs up to full; returns durability restored. */
    public fun repair(amount: Float): Float {
        require(amount >= 0f) { "repair amount must be >= 0" }
        val before = current
        current = min(maxDurability, current + amount)
        return current - before
    }

    /** Repair cost in copper, proportional to missing durability and value. */
    public fun repairCost(itemValue: Int): Int {
        require(itemValue >= 0) { "itemValue must be >= 0" }
        return ((1f - fraction) * itemValue * 0.4f).roundToInt()
    }
}

/** Simple price statistics for economy balancing dashboards. */
public object EconomyStats {
    public fun mean(values: List<Int>): Float = if (values.isEmpty()) 0f else values.sum().toFloat() / values.size

    public fun median(values: List<Int>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[middle].toFloat()
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2f
        }
    }

    public fun standardDeviation(values: List<Int>): Float {
        if (values.size < 2) return 0f
        val mean = mean(values)
        val variance =
            values.sumOf {
                val d = it - mean
                (d * d).toDouble()
            } / values.size
        return sqrt(variance.toFloat())
    }

    /** Gini coefficient of wealth distribution: 0 equal, 1 one wallet owns all. */
    public fun giniCoefficient(balances: List<Int>): Float {
        val positive = balances.filter { it > 0 }.sorted()
        if (positive.size < 2) return 0f
        val total = positive.sum().toFloat()
        var weighted = 0f
        for ((index, value) in positive.withIndex()) {
            weighted += (index + 1) * value
        }
        val n = positive.size.toFloat()
        return ((2f * weighted) / (n * total) - (n + 1f) / n).coerceIn(0f, 1f)
    }

    /** Inflation index: mean price now vs mean base price. */
    public fun inflationIndex(markets: List<Market>): Float {
        var priceSum = 0f
        var baseSum = 0f
        for (market in markets) {
            for (listing in market.listings()) {
                priceSum += listing.price()
                baseSum += listing.commodity.basePrice
            }
        }
        return if (baseSum <= 0f) 1f else priceSum / baseSum
    }

    public fun absDeviation(
        value: Int,
        reference: Int,
    ): Float = if (reference == 0) 0f else abs(value - reference).toFloat() / reference
}
