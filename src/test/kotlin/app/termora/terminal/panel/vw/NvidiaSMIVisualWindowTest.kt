package app.termora.terminal.panel.vw

import kotlin.test.Test
import kotlin.test.assertEquals

class NvidiaSMIVisualWindowTest {

    @Test
    fun testNvidia575AveragePowerDrawAndCurrentPowerLimit() {
        val xml = """
            <?xml version="1.0" ?>
            <!DOCTYPE nvidia_smi_log SYSTEM "nvsmi_device_v12.dtd">
            <nvidia_smi_log>
                <driver_version>575.57.08</driver_version>
                <cuda_version>12.9</cuda_version>
                <attached_gpus>1</attached_gpus>
                <gpu id="00000000:01:00.0">
                    <product_name>NVIDIA GeForce RTX 5090</product_name>
                    <minor_number>0</minor_number>
                    <fb_memory_usage>
                        <total>32607 MiB</total>
                        <used>4096 MiB</used>
                    </fb_memory_usage>
                    <utilization>
                        <gpu_util>42 %</gpu_util>
                    </utilization>
                    <temperature>
                        <gpu_temp>55 C</gpu_temp>
                    </temperature>
                    <gpu_power_readings>
                        <average_power_draw>312.45 W</average_power_draw>
                        <instant_power_draw>325.10 W</instant_power_draw>
                        <current_power_limit>575.00 W</current_power_limit>
                        <max_power_limit>600.00 W</max_power_limit>
                    </gpu_power_readings>
                </gpu>
            </nvidia_smi_log>
        """.trimIndent()

        val result = NvidiaSMIVisualWindow.parseNvidiaSMI(xml)
        assertEquals("575.57.08", result.driverVersion)
        assertEquals("12.9", result.cudaVersion)
        assertEquals(1, result.gpus.size)

        val gpu = result.gpus.first()
        assertEquals("NVIDIA GeForce RTX 5090", gpu.productName)
        assertEquals("312.45 W", gpu.powerUsageText)
        assertEquals(312.45, gpu.powerUsage)
        assertEquals("575.00 W", gpu.powerCapText)
        assertEquals(575.0, gpu.powerCap)
        assertEquals(55.0, gpu.temp)
        assertEquals(42.0, gpu.gpu)
        assertEquals(4096.0, gpu.memoryUsage)
        assertEquals(32607.0, gpu.memoryCap)
    }

    @Test
    fun testNvidia575FallbackToInstantPowerDrawWhenAverageIsNA() {
        val xml = """
            <nvidia_smi_log>
                <driver_version>575.51.02</driver_version>
                <cuda_version>12.9</cuda_version>
                <attached_gpus>1</attached_gpus>
                <gpu id="00000000:02:00.0">
                    <product_name>NVIDIA GeForce RTX 4090</product_name>
                    <minor_number>1</minor_number>
                    <gpu_power_readings>
                        <average_power_draw>N/A</average_power_draw>
                        <instant_power_draw>88.20 W</instant_power_draw>
                        <current_power_limit>[N/A]</current_power_limit>
                        <power_limit>450.00 W</power_limit>
                    </gpu_power_readings>
                </gpu>
            </nvidia_smi_log>
        """.trimIndent()

        val gpu = NvidiaSMIVisualWindow.parseNvidiaSMI(xml).gpus.single()
        assertEquals("88.20 W", gpu.powerUsageText)
        assertEquals(88.20, gpu.powerUsage)
        assertEquals("450.00 W", gpu.powerCapText)
        assertEquals(450.0, gpu.powerCap)
    }

    @Test
    fun testAllUnavailablePowerFieldsResolveToEmptyAndZero() {
        val xml = """
            <nvidia_smi_log>
                <driver_version>575.57.08</driver_version>
                <cuda_version>12.9</cuda_version>
                <attached_gpus>1</attached_gpus>
                <gpu id="00000000:03:00.0">
                    <product_name>NVIDIA T4</product_name>
                    <minor_number>0</minor_number>
                    <gpu_power_readings>
                        <average_power_draw>N/A</average_power_draw>
                        <instant_power_draw>[N/A]</instant_power_draw>
                        <power_draw>Not Supported</power_draw>
                        <current_power_limit>N/A</current_power_limit>
                        <power_limit>[Not Supported]</power_limit>
                        <max_power_limit>N/A</max_power_limit>
                    </gpu_power_readings>
                </gpu>
            </nvidia_smi_log>
        """.trimIndent()

        val gpu = NvidiaSMIVisualWindow.parseNvidiaSMI(xml).gpus.single()
        assertEquals("", gpu.powerUsageText)
        assertEquals(0.0, gpu.powerUsage)
        assertEquals("", gpu.powerCapText)
        assertEquals(0.0, gpu.powerCap)
    }

    @Test
    fun testLegacyPowerReadingsFallback() {
        val xml = """
            <nvidia_smi_log>
                <driver_version>525.105.17</driver_version>
                <cuda_version>12.0</cuda_version>
                <attached_gpus>1</attached_gpus>
                <gpu id="00000000:04:00.0">
                    <product_name>NVIDIA GeForce RTX 3090</product_name>
                    <minor_number>0</minor_number>
                    <power_readings>
                        <power_draw>210.50 W</power_draw>
                        <power_limit>350.00 W</power_limit>
                        <max_power_limit>370.00 W</max_power_limit>
                    </power_readings>
                </gpu>
            </nvidia_smi_log>
        """.trimIndent()

        val gpu = NvidiaSMIVisualWindow.parseNvidiaSMI(xml).gpus.single()
        assertEquals("210.50 W", gpu.powerUsageText)
        assertEquals(210.50, gpu.powerUsage)
        assertEquals("350.00 W", gpu.powerCapText)
        assertEquals(350.0, gpu.powerCap)
    }

    @Test
    fun testPre575GpuPowerReadingsWithPowerDrawAndMaxPowerLimit() {
        val xml = """
            <nvidia_smi_log>
                <driver_version>550.54.15</driver_version>
                <cuda_version>12.4</cuda_version>
                <attached_gpus>1</attached_gpus>
                <gpu id="00000000:05:00.0">
                    <product_name>NVIDIA A100</product_name>
                    <minor_number>0</minor_number>
                    <gpu_power_readings>
                        <power_draw>145.00 W</power_draw>
                        <max_power_limit>300.00 W</max_power_limit>
                    </gpu_power_readings>
                </gpu>
            </nvidia_smi_log>
        """.trimIndent()

        val gpu = NvidiaSMIVisualWindow.parseNvidiaSMI(xml).gpus.single()
        assertEquals("145.00 W", gpu.powerUsageText)
        assertEquals(145.0, gpu.powerUsage)
        assertEquals("300.00 W", gpu.powerCapText)
        assertEquals(300.0, gpu.powerCap)
    }
}
