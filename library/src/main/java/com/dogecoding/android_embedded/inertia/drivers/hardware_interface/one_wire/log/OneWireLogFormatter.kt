package com.dogecoding.android_embedded.inertia.drivers.hardware_interface.one_wire.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter
import com.dogecoding.android_embedded.inertia.components.log.model.LogType

class OneWireLogFormatter : TagLogFormatter(Model.LOG_TAG) {

    companion object {
        fun decodeError(errorCode: Int): String {
            return when (Model.ErrorEnum.fromInt(errorCode)) {
                Model.ErrorEnum.None -> "OK"
                Model.ErrorEnum.NotStarted -> "Not Started"
                Model.ErrorEnum.InvalidPin -> "Invalid Pin"
                Model.ErrorEnum.NoPresence -> "No Presence"
                Model.ErrorEnum.StuckLow -> "Stuck Low"
                Model.ErrorEnum.Busy -> "Busy"
                Model.ErrorEnum.Timeout -> "Timeout"
                Model.ErrorEnum.UnexpectedEcho -> "Unexpected Echo"
                Model.ErrorEnum.InvalidOperation -> "Invalid Op"
                Model.ErrorEnum.Cancelled -> "Cancelled"
                null -> "Error $errorCode"
            }
        }

        fun decodeOperation(operationCode: Int): String {
            return when (Model.OperationEnum.fromInt(operationCode)) {
                Model.OperationEnum.Reset -> "Reset"
                Model.OperationEnum.WriteByte -> "WriteByte"
                Model.OperationEnum.ReadByte -> "ReadByte"
                Model.OperationEnum.ReadBit -> "ReadBit"
                Model.OperationEnum.WriteBit -> "WriteBit"
                null -> "Op $operationCode"
            }
        }

        internal fun formatMessage(type: Int, code: Int, value: Int): String {
            val isBitBang = code >= Model.BITBANG_CODE_OFFSET
            val errorCode = if (isBitBang) code - Model.BITBANG_CODE_OFFSET else code
            val error = Model.ErrorEnum.fromInt(errorCode)

            val prefix = when (type) {
                LogType.Error.value.toInt() -> "❌ "
                LogType.Warning.value.toInt() -> "⚠️ "
                LogType.Info.value.toInt() -> "ℹ️ "
                else -> ""
            }

            if (error == null) {
                return "[1-Wire] ${prefix}Code $code (Val: $value)"
            }

            val transportLabel = if (isBitBang) "BitBang" else "UART"
            val errorLabel = decodeError(errorCode)
            val operationLabel = decodeOperation(value)
            return "[1-Wire $transportLabel] $prefix$errorLabel ($operationLabel)"
        }
    }

    override fun format(context: Context, log: LogDbRecord): CharSequence {
        return SpannableStringBuilder().append(formatMessage(log.type, log.code, log.value))
    }
}
