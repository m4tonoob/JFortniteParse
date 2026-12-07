package me.fungames.jfortniteparse.ue4.objects.core.i18n

import me.fungames.jfortniteparse.exceptions.ParserException
import me.fungames.jfortniteparse.ue4.assets.enums.EDateTimeStyle
import me.fungames.jfortniteparse.ue4.assets.enums.ETextHistoryType
import me.fungames.jfortniteparse.ue4.assets.exports.UStringTable
import me.fungames.jfortniteparse.ue4.assets.reader.FAssetArchive
import me.fungames.jfortniteparse.ue4.assets.writer.FAssetArchiveWriter
import me.fungames.jfortniteparse.ue4.locres.Locres
import me.fungames.jfortniteparse.ue4.objects.core.misc.FDateTime
import me.fungames.jfortniteparse.ue4.objects.uobject.FName
import me.fungames.jfortniteparse.ue4.reader.FArchive
import me.fungames.jfortniteparse.ue4.versions.FEditorObjectVersion
import me.fungames.jfortniteparse.ue4.writer.FArchiveWriter

enum class EFormatArgumentType { Int, UInt, Float, Double, Text, Gender }

enum class ETextGender { Masculine, Feminine, Neuter }

enum class ETransformType { ToLower, ToUpper }

class FText {
    var flags: UInt
    var historyType: ETextHistoryType
    var textHistory: FTextHistory
    var text: String

    constructor(Ar: FArchive) {
        flags = Ar.readUInt32()
        historyType = ETextHistoryType.valueOfByte(Ar.readInt8())
        textHistory = when (historyType) {
            ETextHistoryType.None -> FTextHistory.None(Ar)
            ETextHistoryType.Base -> FTextHistory.Base(Ar)
            ETextHistoryType.NamedFormat -> FTextHistory.NamedFormat(Ar)
            ETextHistoryType.OrderedFormat -> FTextHistory.OrderedFormat(Ar)
            ETextHistoryType.ArgumentFormat -> FTextHistory.ArgumentFormat(Ar)
            ETextHistoryType.AsNumber,
            ETextHistoryType.AsPercent,
            ETextHistoryType.AsCurrency -> FTextHistory.AsCurrency(Ar, historyType)
            ETextHistoryType.AsDate -> FTextHistory.AsDate(Ar)
            ETextHistoryType.AsTime -> FTextHistory.AsTime(Ar)
            ETextHistoryType.AsDateTime -> FTextHistory.AsDateTime(Ar)
            ETextHistoryType.Transform -> FTextHistory.Transform(Ar)
            ETextHistoryType.StringTableEntry -> FTextHistory.StringTableEntry(Ar)
            ETextHistoryType.TextGenerator -> FTextHistory.TextGenerator(Ar)
        }
        text = textHistory.text
    }

    fun copy() = FText(flags, historyType, textHistory)

    fun serialize(Ar: FArchiveWriter) {
        Ar.writeUInt32(flags)
        Ar.writeInt8(historyType.value)
        textHistory.serialize(Ar)
    }

    override fun toString() = text

    constructor(sourceString: String) : this("", "", sourceString)

    constructor(namespace: String, key: String, sourceString: String) : this(namespace, key, sourceString, 0u, ETextHistoryType.Base)

    constructor(namespace: String, key: String, sourceString: String, flags: UInt = 0u, historyType: ETextHistoryType = ETextHistoryType.Base) :
        this(flags, historyType, FTextHistory.Base(namespace, key, sourceString))

    constructor(flags: UInt, historyType: ETextHistoryType, textHistory: FTextHistory) {
        this.flags = flags
        this.historyType = historyType
        this.textHistory = textHistory
        this.text = textHistory.text
    }

    fun textForLocres(locres: Locres?) = textHistory.localized(locres)
}

sealed class FTextHistory {
    class None : FTextHistory {
        var cultureInvariantString: String? = null
        override val text: String
            get() = cultureInvariantString ?: ""

        constructor()

        constructor(Ar: FArchive) {
            if (FEditorObjectVersion.get(Ar) >= FEditorObjectVersion.CultureInvariantTextSerializationKeyStability) {
                val hasCultureInvariantString = Ar.readBoolean()
                if (hasCultureInvariantString) {
                    cultureInvariantString = Ar.readString()
                }
            }
        }

        override fun serialize(Ar: FArchiveWriter) {
            val bHasCultureInvariantString = cultureInvariantString.isNullOrEmpty()
            Ar.writeBoolean(bHasCultureInvariantString)
            if (bHasCultureInvariantString) {
                Ar.writeString(cultureInvariantString!!)
            }
        }
    }

    class Base : FTextHistory {
        var namespace: String
        var key: String
        var sourceString: String
        override val text: String
            get() = sourceString

        override fun localized(locres: Locres?) = locres?.texts?.stringData?.get(namespace)?.get(key) ?: text

        constructor(Ar: FArchive) {
            namespace = Ar.readString()
            key = Ar.readString()
            sourceString = Ar.readString()
        }

        constructor(namespace: String, key: String, sourceString: String) {
            this.namespace = namespace
            this.key = key
            this.sourceString = sourceString
        }

        override fun serialize(Ar: FArchiveWriter) {
            Ar.writeString(namespace)
            Ar.writeString(key)
            Ar.writeString(sourceString)
        }
    }

    class NamedFormat : FTextHistory {
        var sourceFmt: FText
        var arguments: MutableMap<String, FFormatArgumentValue>

        override val text: String
            get() = localized(null)

        override fun localized(locres: Locres?) = arguments.entries.fold(sourceFmt.textForLocres(locres)) { acc, (name, value) ->
            acc.replace("{$name}", value.textForLocres(locres))
        }

        constructor(Ar: FArchive) {
            sourceFmt = FText(Ar)
            arguments = Ar.readTMap { Ar.readString() to FFormatArgumentValue(Ar) }
        }

        constructor(sourceFmt: FText, arguments: MutableMap<String, FFormatArgumentValue>) {
            this.sourceFmt = sourceFmt
            this.arguments = arguments
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceFmt.serialize(Ar)
            Ar.writeTMap(arguments) { name, value ->
                Ar.writeString(name)
                value.serialize(Ar)
            }
        }
    }

    class OrderedFormat : FTextHistory {
        var sourceFmt: FText
        var arguments: Array<FFormatArgumentValue>

        override val text: String
            get() = localized(null)

        override fun localized(locres: Locres?) = arguments.withIndex().fold(sourceFmt.textForLocres(locres)) { acc, (i, value) ->
            acc.replace("{$i}", value.textForLocres(locres))
        }

        constructor(Ar: FArchive) {
            sourceFmt = FText(Ar)
            arguments = Ar.readTArray { FFormatArgumentValue(Ar) }
        }

        constructor(sourceFmt: FText, arguments: Array<FFormatArgumentValue>) {
            this.sourceFmt = sourceFmt
            this.arguments = arguments
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceFmt.serialize(Ar)
            Ar.writeTArray(arguments) { it.serialize(Ar) }
        }
    }

    class ArgumentFormat : FTextHistory {
        var sourceFmt: FText
        var arguments: Array<FFormatArgumentData>

        override val text: String
            get() = localized(null)

        override fun localized(locres: Locres?) = arguments.fold(sourceFmt.textForLocres(locres)) { acc, arg ->
            acc.replace("{${arg.argumentName}}", arg.argumentValue.textForLocres(locres))
        }

        constructor(Ar: FArchive) {
            sourceFmt = FText(Ar)
            arguments = Ar.readTArray { FFormatArgumentData(Ar) }
        }

        constructor(sourceFmt: FText, arguments: Array<FFormatArgumentData>) {
            this.sourceFmt = sourceFmt
            this.arguments = arguments
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceFmt.serialize(Ar)
            Ar.writeTArray(arguments) { it.serialize(Ar) }
        }
    }

    /** Shared by AsNumber, AsPercent and AsCurrency; only AsCurrency stores a currency code. */
    class AsCurrency : FTextHistory {
        var historyType = ETextHistoryType.AsCurrency
        /** The currency used to format the number. */
        var currencyCode = ""
        /** The source value to format from */
        var sourceValue: FFormatArgumentValue
        /** All the formatting options available to format using. This can be empty. */
        var formatOptions: FNumberFormattingOptions? = null
        /** The culture to format using */
        var targetCulture: String

        override val text: String
            get() = sourceValue.toString()

        constructor(Ar: FArchive, historyType: ETextHistoryType) {
            this.historyType = historyType
            if (historyType == ETextHistoryType.AsCurrency && Ar.ver >= 389) { // VER_UE4_ADDED_CURRENCY_CODE_TO_FTEXT
                currencyCode = Ar.readString()
            }
            sourceValue = FFormatArgumentValue(Ar)
            val hasFormatOptions = Ar.readBoolean()
            if (hasFormatOptions) {
                formatOptions = FNumberFormattingOptions(Ar)
            }
            targetCulture = Ar.readString()
        }

        constructor(currencyCode: String, sourceValue: FFormatArgumentValue, formatOptions: FNumberFormattingOptions?, targetCulture: String) : super() {
            this.currencyCode = currencyCode
            this.sourceValue = sourceValue
            this.formatOptions = formatOptions
            this.targetCulture = targetCulture
        }

        override fun serialize(Ar: FArchiveWriter) {
            if (historyType == ETextHistoryType.AsCurrency && Ar.ver >= 389) { // VER_UE4_ADDED_CURRENCY_CODE_TO_FTEXT
                Ar.writeString(currencyCode)
            }
            sourceValue.serialize(Ar)
            Ar.writeBoolean(formatOptions != null)
            formatOptions?.serialize(Ar)
            Ar.writeString(targetCulture)
        }
    }

    class AsDateTime : FTextHistory {
        var sourceDateTime: FDateTime
        var dateStyle: EDateTimeStyle
        var timeStyle: EDateTimeStyle
        var timeZone: String
        var targetCulture: String
        override val text: String
            get() = "$timeZone: ${sourceDateTime.date}"

        constructor(Ar: FArchive) {
            sourceDateTime = FDateTime(Ar)
            dateStyle = EDateTimeStyle.values()[Ar.readInt8().toInt()]
            timeStyle = EDateTimeStyle.values()[Ar.readInt8().toInt()]
            timeZone = Ar.readString()
            targetCulture = Ar.readString()
        }

        constructor(
            sourceDateTime: FDateTime,
            dateStyle: EDateTimeStyle,
            timeStyle: EDateTimeStyle,
            timeZone: String,
            targetCulture: String
        ) : super() {
            this.sourceDateTime = sourceDateTime
            this.dateStyle = dateStyle
            this.timeStyle = timeStyle
            this.timeZone = timeZone
            this.targetCulture = targetCulture
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceDateTime.serialize(Ar)
            Ar.writeInt8(dateStyle.ordinal.toByte())
            Ar.writeInt8(timeStyle.ordinal.toByte())
            Ar.writeString(timeZone)
            Ar.writeString(targetCulture)
        }
    }

    class AsDate : FTextHistory {
        var sourceDateTime: FDateTime
        var dateStyle: EDateTimeStyle
        var timeZone: String
        var targetCulture: String
        override val text: String
            get() = "$timeZone: ${sourceDateTime.date}"

        constructor(Ar: FArchive) {
            sourceDateTime = FDateTime(Ar)
            dateStyle = EDateTimeStyle.values()[Ar.readInt8().toInt()]
            timeZone = Ar.readString()
            targetCulture = Ar.readString()
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceDateTime.serialize(Ar)
            Ar.writeInt8(dateStyle.ordinal.toByte())
            Ar.writeString(timeZone)
            Ar.writeString(targetCulture)
        }
    }

    class AsTime : FTextHistory {
        var sourceDateTime: FDateTime
        var timeStyle: EDateTimeStyle
        var timeZone: String
        var targetCulture: String
        override val text: String
            get() = "$timeZone: ${sourceDateTime.date}"

        constructor(Ar: FArchive) {
            sourceDateTime = FDateTime(Ar)
            timeStyle = EDateTimeStyle.values()[Ar.readInt8().toInt()]
            timeZone = Ar.readString()
            targetCulture = Ar.readString()
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceDateTime.serialize(Ar)
            Ar.writeInt8(timeStyle.ordinal.toByte())
            Ar.writeString(timeZone)
            Ar.writeString(targetCulture)
        }
    }

    class Transform : FTextHistory {
        var sourceText: FText
        var transformType: ETransformType
        override val text: String
            get() = localized(null)

        override fun localized(locres: Locres?): String {
            val source = sourceText.textForLocres(locres)
            return when (transformType) {
                ETransformType.ToLower -> source.lowercase()
                ETransformType.ToUpper -> source.uppercase()
            }
        }

        constructor(Ar: FArchive) {
            sourceText = FText(Ar)
            transformType = ETransformType.values()[Ar.read()]
        }

        override fun serialize(Ar: FArchiveWriter) {
            sourceText.serialize(Ar)
            Ar.write(transformType.ordinal)
        }
    }

    /** Reads only the type id, matching CUE4Parse; generator contents are not parsed. */
    class TextGenerator : FTextHistory {
        var generatorTypeId: FName
        override val text: String
            get() = generatorTypeId.text

        constructor(Ar: FArchive) {
            generatorTypeId = Ar.readFName()
        }

        override fun serialize(Ar: FArchiveWriter) {
            Ar.writeFName(generatorTypeId)
        }
    }

    class StringTableEntry : FTextHistory {
        /** The string table ID being referenced */
        var tableId: FName
        /** The key within the string table being referenced */
        var key: String

        override val text: String
        /** Locres namespace of the translations: the table's own, or the table id when the table or key is missing (as CUE4Parse) */
        var namespace: String

        constructor(Ar: FArchive) {
            if (Ar !is FAssetArchive) {
                throw ParserException("Tried to load a string table entry with wrong archive type")
            }
            tableId = Ar.readFName()
            key = Ar.readString()
            // A missing table or key must not fail the whole package
            val table = Ar.provider?.loadObject<UStringTable>(tableId.text)
            text = table?.entries?.get(key) ?: ""
            namespace = if (table?.entries?.containsKey(key) == true) table.tableNamespace else tableId.text
        }

        constructor(tableId: FName, key: String, text: String, namespace: String = tableId.text) {
            this.tableId = tableId
            this.key = key
            this.text = text
            this.namespace = namespace
        }

        override fun localized(locres: Locres?) = locres?.texts?.stringData?.get(namespace)?.get(key) ?: text

        override fun serialize(Ar: FArchiveWriter) {
            if (Ar !is FAssetArchiveWriter) {
                throw ParserException("Tried to save a string table entry with wrong archive type")
            }
            Ar.writeFName(tableId)
            Ar.writeString(key)
        }
    }

    abstract fun serialize(Ar: FArchiveWriter)
    abstract val text: String
    open fun localized(locres: Locres?) = text
}

enum class ERoundingMode {
    /** Rounds to the nearest place, equidistant ties go to the value which is closest to an even value: 1.5 becomes 2, 0.5 becomes 0 */
    HalfToEven,
    /** Rounds to nearest place, equidistant ties go to the value which is further from zero: -0.5 becomes -1.0, 0.5 becomes 1.0 */
    HalfFromZero,
    /** Rounds to nearest place, equidistant ties go to the value which is closer to zero: -0.5 becomes 0, 0.5 becomes 0. */
    HalfToZero,
    /** Rounds to the value which is further from zero, "larger" in absolute value: 0.1 becomes 1, -0.1 becomes -1 */
    FromZero,
    /** Rounds to the value which is closer to zero, "smaller" in absolute value: 0.1 becomes 0, -0.1 becomes 0 */
    ToZero,
    /** Rounds to the value which is more negative: 0.1 becomes 0, -0.1 becomes -1 */
    ToNegativeInfinity,
    /** Rounds to the value which is more positive: 0.1 becomes 1, -0.1 becomes 0 */
    ToPositiveInfinity,
}

class FNumberFormattingOptions {
    var alwaysSign: Boolean
    var useGrouping: Boolean
    var roundingMode: ERoundingMode
    var minimumIntegralDigits: Int
    var maximumIntegralDigits: Int
    var minimumFractionalDigits: Int
    var maximumFractionalDigits: Int

    constructor(Ar: FArchive) {
        alwaysSign = FEditorObjectVersion.get(Ar) >= FEditorObjectVersion.AddedAlwaysSignNumberFormattingOption && Ar.readBoolean()
        useGrouping = Ar.readBoolean()
        roundingMode = ERoundingMode.values()[Ar.read()]
        minimumIntegralDigits = Ar.readInt32()
        maximumIntegralDigits = Ar.readInt32()
        minimumFractionalDigits = Ar.readInt32()
        maximumFractionalDigits = Ar.readInt32()
    }

    constructor(alwaysSign: Boolean, useGrouping: Boolean, roundingMode: ERoundingMode, minimumIntegralDigits: Int, maximumIntegralDigits: Int, minimumFractionalDigits: Int, maximumFractionalDigits: Int) {
        this.alwaysSign = alwaysSign
        this.useGrouping = useGrouping
        this.roundingMode = roundingMode
        this.minimumIntegralDigits = minimumIntegralDigits
        this.maximumIntegralDigits = maximumIntegralDigits
        this.minimumFractionalDigits = minimumFractionalDigits
        this.maximumFractionalDigits = maximumFractionalDigits
    }

    fun serialize(Ar: FArchiveWriter) {
        Ar.writeBoolean(alwaysSign)
        Ar.writeBoolean(useGrouping)
        Ar.write(roundingMode.ordinal)
        Ar.writeInt32(minimumIntegralDigits)
        Ar.writeInt32(maximumIntegralDigits)
        Ar.writeInt32(minimumFractionalDigits)
        Ar.writeInt32(maximumFractionalDigits)
    }
}

class FFormatArgumentValue {
    var type: EFormatArgumentType
    var value: Any

    constructor(Ar: FArchive) {
        type = EFormatArgumentType.values()[Ar.readInt8().toInt()]
        value = when (type) {
            EFormatArgumentType.Int -> Ar.readInt64()
            EFormatArgumentType.UInt -> Ar.readUInt64()
            EFormatArgumentType.Float -> Ar.readFloat32()
            EFormatArgumentType.Double -> Ar.readDouble()
            EFormatArgumentType.Text -> FText(Ar)
            EFormatArgumentType.Gender -> ETextGender.values()[Ar.readUInt64().toInt()]
        }
    }

    constructor(type: EFormatArgumentType, value: Any) {
        this.type = type
        this.value = value
    }

    fun textForLocres(locres: Locres?) = (value as? FText)?.textForLocres(locres) ?: value.toString()

    override fun toString() = textForLocres(null)

    fun serialize(Ar: FArchiveWriter) {
        Ar.writeInt8(type.ordinal.toByte())
        when (type) {
            EFormatArgumentType.Int -> Ar.writeInt64(value as Long)
            EFormatArgumentType.UInt -> Ar.writeUInt64(value as ULong)
            EFormatArgumentType.Float -> Ar.writeFloat32(value as Float)
            EFormatArgumentType.Double -> Ar.writeDouble(value as Double)
            EFormatArgumentType.Text -> (value as FText).serialize(Ar)
            EFormatArgumentType.Gender -> Ar.writeUInt64((value as ETextGender).ordinal.toULong())
        }
    }
}

class FFormatArgumentData {
    var argumentName: String
    var argumentValue: FFormatArgumentValue

    constructor(Ar: FArchive) {
        argumentName = Ar.readString()
        argumentValue = FFormatArgumentValue(Ar)
    }

    constructor(argumentName: String, argumentValue: FFormatArgumentValue) {
        this.argumentName = argumentName
        this.argumentValue = argumentValue
    }

    fun serialize(Ar: FArchiveWriter) {
        Ar.writeString(argumentName)
        argumentValue.serialize(Ar)
    }
}