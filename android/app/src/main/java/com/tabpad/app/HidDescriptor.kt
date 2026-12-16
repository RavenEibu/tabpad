package com.tabpad.app

/**
 * HID Report Descriptor for:
 *  - Report ID 1 (Input):   5-finger Parallel Precision Touchpad (29 bytes)
 *                           5 x [tip(1b)|conf(1b)|id(6b), x(u16), y(u16)] + scanTime(u16) + count(u8) + btn(u8)
 *  - Report ID 2 (Feature): Contact Count Maximum (5) + Button Type (0 = ClickPad) (1 byte)
 *  - Report ID 3 (Feature): Input Mode Configuration (3 = Precision Touchpad) (1 byte)
 *  - Report ID 4 (Feature): Selective Reporting (Surface + Button switches) (1 byte)
 *  - Report ID 5 (Feature): Windows PTP THQA Certification Blob (256 bytes)
 *  - Report ID 6 (Input):   Consumer Control (Volume Up, Volume Down, Mute) (1 byte)
 *
 * Compatible with Linux hid-multitouch + libinput (ID_INPUT_TOUCHPAD=1) and Windows Precision Touchpad.
 */
object HidDescriptor {
    const val REPORT_ID_TOUCHPAD: Int = 1
    const val REPORT_ID_CAPS: Int = 2
    const val REPORT_ID_INPUT_MODE: Int = 3
    const val REPORT_ID_SELECTIVE: Int = 4
    const val REPORT_ID_THQA: Int = 5
    const val REPORT_ID_MEDIA: Int = 6

    const val MAX_CONTACTS: Int = 5
    const val TOUCHPAD_REPORT_SIZE: Int = 29

    private fun fingerBlock(): IntArray = intArrayOf(
        0x05, 0x0D,                   // Usage Page (Digitizers)
        0x09, 0x22,                   // Usage (Finger)
        0xA1, 0x02,                   // Collection (Logical)
        0x09, 0x42,                   //   Usage (Tip Switch)
        0x09, 0x47,                   //   Usage (Confidence)
        0x15, 0x00,                   //   Logical Minimum (0)
        0x25, 0x01,                   //   Logical Maximum (1)
        0x75, 0x01,                   //   Report Size (1)
        0x95, 0x02,                   //   Report Count (2)
        0x81, 0x02,                   //   Input (Data, Var, Abs)
        0x09, 0x51,                   //   Usage (Contact Identifier)
        0x15, 0x00,                   //   Logical Minimum (0)
        0x25, 0x3F,                   //   Logical Maximum (63)
        0x75, 0x06,                   //   Report Size (6)
        0x95, 0x01,                   //   Report Count (1)
        0x81, 0x02,                   //   Input (Data, Var, Abs)
        // X: Logical 0..4095, Physical 0..1570 (157.0 mm)
        0x05, 0x01,                   //   Usage Page (Generic Desktop)
        0x09, 0x30,                   //   Usage (X)
        0x15, 0x00,                   //   Logical Minimum (0)
        0x26, 0xFF, 0x0F,             //   Logical Maximum (4095)
        0x35, 0x00,                   //   Physical Minimum (0)
        0x46, 0x22, 0x06,             //   Physical Maximum (1570 -> 15.70 cm = 157 mm)
        0x55, 0x0E,                   //   Unit Exponent (-2)
        0x65, 0x11,                   //   Unit (SI Lin: cm)
        0x75, 0x10,                   //   Report Size (16)
        0x95, 0x01,                   //   Report Count (1)
        0x81, 0x02,                   //   Input (Data, Var, Abs)
        // Y: Logical 0..2559, Physical 0..980 (98.0 mm)
        0x09, 0x31,                   //   Usage (Y)
        0x26, 0xFF, 0x09,             //   Logical Maximum (2559)
        0x46, 0xD4, 0x03,             //   Physical Maximum (980 -> 9.80 cm = 98 mm)
        0x81, 0x02,                   //   Input (Data, Var, Abs)
        // Reset physical / units
        0x35, 0x00,                   //   Physical Minimum (0)
        0x45, 0x00,                   //   Physical Maximum (0)
        0x55, 0x00,                   //   Unit Exponent (0)
        0x65, 0x00,                   //   Unit (None)
        0xC0                          // End Collection (Logical)
    )

    val REPORT_MAP: ByteArray by lazy {
        val out = ArrayList<Int>(512)
        fun add(vararg bytes: Int) {
            for (b in bytes) out.add(b)
        }

        // === Top-Level Collection 1: Precision Touchpad ===
        add(
            0x05, 0x0D,               // Usage Page (Digitizers)
            0x09, 0x05,               // Usage (Touch Pad)
            0xA1, 0x01,               // Collection (Application)
            0x85, REPORT_ID_TOUCHPAD  //   Report ID (1)
        )

        val finger = fingerBlock()
        repeat(MAX_CONTACTS) {
            for (b in finger) out.add(b)
        }

        // Scan Time (100us units, uint16)
        add(
            0x05, 0x0D,               //   Usage Page (Digitizers)
            0x55, 0x0C,               //   Unit Exponent (-4)
            0x66, 0x01, 0x10,         //   Unit (Seconds)
            0x09, 0x56,               //   Usage (Scan Time)
            0x15, 0x00,               //   Logical Minimum (0)
            0x27, 0xFF, 0xFF, 0x00, 0x00, // Logical Maximum (65535)
            0x75, 0x10,               //   Report Size (16)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x02,               //   Input (Data, Var, Abs)
            0x55, 0x00,               //   Unit Exponent (0)
            0x65, 0x00,               //   Unit (None)
            // Contact Count (uint8)
            0x09, 0x54,               //   Usage (Contact Count)
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, MAX_CONTACTS,       //   Logical Maximum (5)
            0x75, 0x08,               //   Report Size (8)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x02,               //   Input (Data, Var, Abs)
            // Physical ClickPad Button 1
            0x05, 0x09,               //   Usage Page (Button)
            0x09, 0x01,               //   Usage (Button 1)
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, 0x01,               //   Logical Maximum (1)
            0x75, 0x01,               //   Report Size (1)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x02,               //   Input (Data, Var, Abs)
            0x75, 0x07,               //   Report Size (7)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x03                //   Input (Const)
        )

        // Feature Report ID 2: Contact Count Maximum + Button Type
        add(
            0x05, 0x0D,               //   Usage Page (Digitizers)
            0x85, REPORT_ID_CAPS,     //   Report ID (2)
            0x09, 0x55,               //   Usage (Contact Count Maximum)
            0x09, 0x59,               //   Usage (Pad Type / Button Type)
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, 0x0F,               //   Logical Maximum (15)
            0x75, 0x04,               //   Report Size (4)
            0x95, 0x02,               //   Report Count (2)
            0xB1, 0x02                //   Feature (Data, Var, Abs)
        )

        // Feature Report ID 5: Windows PTP THQA Certification Blob (256 bytes)
        add(
            0x06, 0x00, 0xFF,         //   Usage Page (Vendor Defined 0xFF00)
            0x85, REPORT_ID_THQA,     //   Report ID (5)
            0x09, 0xC5,               //   Usage (0xC5)
            0x15, 0x00,               //   Logical Minimum (0)
            0x26, 0xFF, 0x00,         //   Logical Maximum (255)
            0x75, 0x08,               //   Report Size (8)
            0x96, 0x00, 0x01,         //   Report Count (256)
            0xB1, 0x02,               //   Feature (Data, Var, Abs)
            0xC0                      // End Collection (Application - Touch Pad)
        )

        // === Top-Level Collection 2: Touchpad Configuration ===
        add(
            0x05, 0x0D,               // Usage Page (Digitizers)
            0x09, 0x0E,               // Usage (Configuration)
            0xA1, 0x01,               // Collection (Application)
            0x85, REPORT_ID_INPUT_MODE, // Report ID (3)
            0x09, 0x22,               //   Usage (Finger)
            0xA1, 0x02,               //   Collection (Logical)
            0x09, 0x52,               //     Usage (Input Mode)
            0x15, 0x00,               //     Logical Minimum (0)
            0x25, 0x0A,               //     Logical Maximum (10)
            0x75, 0x08,               //     Report Size (8)
            0x95, 0x01,               //     Report Count (1)
            0xB1, 0x02,               //     Feature (Data, Var, Abs)
            0xC0,                     //   End Collection (Logical)
            0x85, REPORT_ID_SELECTIVE,//   Report ID (4)
            0x09, 0x22,               //   Usage (Finger)
            0xA1, 0x02,               //   Collection (Logical)
            0x09, 0x57,               //     Usage (Surface Switch)
            0x09, 0x58,               //     Usage (Button Switch)
            0x15, 0x00,               //     Logical Minimum (0)
            0x25, 0x01,               //     Logical Maximum (1)
            0x75, 0x01,               //     Report Size (1)
            0x95, 0x02,               //     Report Count (2)
            0xB1, 0x02,               //     Feature (Data, Var, Abs)
            0x75, 0x06,               //     Report Size (6)
            0x95, 0x01,               //     Report Count (1)
            0xB1, 0x03,               //     Feature (Const)
            0xC0,                     //   End Collection (Logical)
            0xC0                      // End Collection (Application - Configuration)
        )

        // === Top-Level Collection 3: Consumer Control (Volume Up / Down / Mute) ===
        add(
            0x05, 0x0C,               // Usage Page (Consumer)
            0x09, 0x01,               // Usage (Consumer Control)
            0xA1, 0x01,               // Collection (Application)
            0x85, REPORT_ID_MEDIA,    //   Report ID (6)
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, 0x01,               //   Logical Maximum (1)
            0x75, 0x01,               //   Report Size (1)
            0x95, 0x03,               //   Report Count (3)
            0x09, 0xE9,               //   Usage (Volume Increment)
            0x09, 0xEA,               //   Usage (Volume Decrement)
            0x09, 0xE2,               //   Usage (Mute)
            0x81, 0x02,               //   Input (Data, Var, Abs)
            0x75, 0x05,               //   Report Size (5)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x03,               //   Input (Const)
            0xC0                      // End Collection (Application - Consumer)
        )

        ByteArray(out.size) { out[it].toByte() }
    }

    val THQA_CERT_BLOB: ByteArray = ByteArray(256).apply {
        // Standard public Microsoft Precision Touchpad test certification header
        val prefix = intArrayOf(
            0xFC, 0x28, 0xFE, 0x84, 0x40, 0xCB, 0x9A, 0x87,
            0x0D, 0xBE, 0x57, 0x3C, 0xB6, 0x70, 0x09, 0x88
        )
        for (i in prefix.indices) this[i] = prefix[i].toByte()
    }
}
