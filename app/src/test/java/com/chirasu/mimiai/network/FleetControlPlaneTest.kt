package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.BuiltIns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetControlPlaneTest {

    @Test
    fun `parseIntent resolves slash exec and at-node commands`() {
        val slash = FleetControlPlane.parseIntent("/exec demo-guardian lsblk -f", BuiltIns.CHARACTER_MIMI)
        assertTrue(slash is FleetControlIntent.ExecCommand)
        slash as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-guardian"), slash.targets.map { it.hostname })
        assertEquals("lsblk -f", slash.command)

        val atCmd = FleetControlPlane.parseIntent("@shiori `df -h`", BuiltIns.CHARACTER_MIMI)
        assertTrue(atCmd is FleetControlIntent.ExecCommand)
        atCmd as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-exit-01"), atCmd.targets.map { it.hostname })
        assertEquals("df -h", atCmd.command)
    }

    @Test
    fun `parseIntent resolves natural language backtick commands and lsblk shortcut`() {
        val backtick = FleetControlPlane.parseIntent(
            "Mimi, run `systemctl --failed` on aegis and prism",
            BuiltIns.CHARACTER_MIMI
        )
        assertTrue(backtick is FleetControlIntent.ExecCommand)
        backtick as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-bastion", "demo-pi5"), backtick.targets.map { it.hostname })
        assertEquals("systemctl --failed", backtick.command)

        val lsblk = FleetControlPlane.parseIntent("check lsblk on demo-guardian", BuiltIns.CHARACTER_MIMI)
        assertTrue(lsblk is FleetControlIntent.ExecCommand)
        lsblk as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-guardian"), lsblk.targets.map { it.hostname })
        assertTrue(lsblk.command.startsWith("lsblk"))
    }

    @Test
    fun `parseIntent resolves reboots and cross-distro updates`() {
        val reboot = FleetControlPlane.parseIntent("reboot demo-guardian", BuiltIns.CHARACTER_MIMI)
        assertTrue(reboot is FleetControlIntent.RebootNode)
        assertEquals(listOf("demo-guardian"), reboot?.targets?.map { it.hostname })

        val restratTypo = FleetControlPlane.parseIntent("restrat node ward", BuiltIns.CHARACTER_MIMI)
        assertTrue(restratTypo is FleetControlIntent.RebootNode)
        assertEquals(listOf("demo-guardian"), restratTypo?.targets?.map { it.hostname })

        val politeRestart = FleetControlPlane.parseIntent("can you restart shiori", BuiltIns.CHARACTER_MIMI)
        assertTrue(politeRestart is FleetControlIntent.RebootNode)
        assertEquals(listOf("demo-exit-01"), politeRestart?.targets?.map { it.hostname })

        val checkUpd = FleetControlPlane.parseIntent("check for updates on shiori", BuiltIns.CHARACTER_MIMI)
        assertTrue(checkUpd is FleetControlIntent.CheckUpdates)
        assertEquals(listOf("demo-exit-01"), checkUpd?.targets?.map { it.hostname })

        val applyUpd = FleetControlPlane.parseIntent("install updates on aegis", BuiltIns.CHARACTER_MIMI)
        assertTrue(applyUpd is FleetControlIntent.ApplyUpdates)
        assertEquals(listOf("demo-bastion"), applyUpd?.targets?.map { it.hostname })

        val bareUpdateNode = FleetControlPlane.parseIntent("update node ward", BuiltIns.CHARACTER_MIMI)
        assertTrue(bareUpdateNode is FleetControlIntent.ApplyUpdates)
        assertEquals(listOf("demo-guardian"), bareUpdateNode?.targets?.map { it.hostname })
    }

    @Test
    fun `parseIntent resolves package installation and service restarts`() {
        val install1 = FleetControlPlane.parseIntent("install htop on demo-guardian", BuiltIns.CHARACTER_MIMI)
        assertTrue(install1 is FleetControlIntent.InstallPackage)
        install1 as FleetControlIntent.InstallPackage
        assertEquals(listOf("demo-guardian"), install1.targets.map { it.hostname })
        assertEquals("htop", install1.packages)

        val installMulti = FleetControlPlane.parseIntent("install btop and fastfetch on node lab", BuiltIns.CHARACTER_MIMI)
        assertTrue(installMulti is FleetControlIntent.InstallPackage)
        installMulti as FleetControlIntent.InstallPackage
        assertEquals(listOf("demo-lab"), installMulti.targets.map { it.hostname })
        assertEquals("btop fastfetch", installMulti.packages)

        val slashInstall = FleetControlPlane.parseIntent("/install ward nvtop", BuiltIns.CHARACTER_MIMI)
        assertTrue(slashInstall is FleetControlIntent.InstallPackage)
        slashInstall as FleetControlIntent.InstallPackage
        assertEquals(listOf("demo-guardian"), slashInstall.targets.map { it.hostname })
        assertEquals("nvtop", slashInstall.packages)

        val svcRestart = FleetControlPlane.parseIntent("restart service sshd on demo-guardian", BuiltIns.CHARACTER_MIMI)
        assertTrue(svcRestart is FleetControlIntent.ExecCommand)
        svcRestart as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-guardian"), svcRestart.targets.map { it.hostname })
        assertTrue(svcRestart.command.contains("systemctl restart sshd"))
    }

    @Test
    fun `buildOverseerGrantScript provisions sudoers doas groups and polkit`() {
        val scoped = FleetKeyManager.buildOverseerGrantScript("kokoro")
        assertTrue(scoped.contains("NOPASSWD:"))
        assertTrue(!scoped.contains("NOPASSWD: ALL"))
        assertTrue(scoped.contains("!requiretty"))
        assertTrue(scoped.contains("usermod -aG"))

        val full = FleetKeyManager.buildOverseerGrantScript("kokoro", fullRoot = true)
        assertTrue(full.contains("NOPASSWD: ALL"))
        assertTrue(full.contains("!requiretty"))
        assertTrue(full.contains("permit nopass"))
        assertTrue(full.contains("usermod -aG"))
        assertTrue(full.contains("polkit.Result.YES"))
    }

    @Test
    fun `parseIntent denies control plane actions to non-Mimi characters`() {
        assertNull(FleetControlPlane.parseIntent("/exec demo-guardian lsblk", BuiltIns.CHARACTER_YUI))
        assertNull(FleetControlPlane.parseIntent("reboot demo-guardian", BuiltIns.CHARACTER_AOI))
    }

    @Test
    fun `FleetCommandGuard blocks catastrophic commands and allows safe commands`() {
        assertNotNull(FleetCommandGuard.checkBlocked("sudo rm -rf /"))
        assertNotNull(FleetCommandGuard.checkBlocked("mkfs.ext4 /dev/nvme0n1p2"))
        assertNotNull(FleetCommandGuard.checkBlocked("dd if=/dev/zero of=/dev/sda bs=1M"))
        assertNotNull(FleetCommandGuard.checkBlocked("rm -f ~/.ssh/authorized_keys"))

        assertNull(FleetCommandGuard.checkBlocked("lsblk -o NAME,SIZE,FSTYPE,MOUNTPOINTS"))
        assertNull(FleetCommandGuard.checkBlocked("df -h"))
        assertNull(FleetCommandGuard.checkBlocked("sudo systemctl restart ollama"))
    }

    @Test
    fun `FleetCommandGuard prepares headless sudo -S command`() {
        val (withPass, pipe1) = FleetCommandGuard.prepareSudoCommand("sudo systemctl status sshd", hasPassword = true)
        assertEquals("sudo -S -p '' systemctl status sshd", withPass)
        assertTrue(pipe1)

        val (noPass, pipe2) = FleetCommandGuard.prepareSudoCommand("sudo systemctl status sshd", hasPassword = false)
        assertEquals("sudo -n systemctl status sshd", noPass)
        assertTrue(!pipe2)
    }

    @Test
    fun `parseIntent resolves force reboot and force upgrade flags`() {
        val normalReboot = FleetControlPlane.parseIntent("/reboot demo-guardian", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.RebootNode
        assertTrue(!normalReboot.force)

        val bangReboot = FleetControlPlane.parseIntent("/reboot! demo-guardian", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.RebootNode
        assertTrue(bangReboot.force)
        assertEquals(listOf("demo-guardian"), bangReboot.targets.map { it.hostname })

        val flagReboot = FleetControlPlane.parseIntent("/reboot --force shiori", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.RebootNode
        assertTrue(flagReboot.force)
        assertEquals(listOf("demo-exit-01"), flagReboot.targets.map { it.hostname })

        val bangUpgrade = FleetControlPlane.parseIntent("/update! aegis", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ApplyUpdates
        assertTrue(bangUpgrade.force)
        assertEquals(listOf("demo-bastion"), bangUpgrade.targets.map { it.hostname })
    }

    @Test
    fun `parseIntent resolves fleet-wide and targeted PQC audits`() {
        val slashAll = FleetControlPlane.parseIntent("/pqc-audit", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.PqcAudit
        assertTrue(slashAll.allFleet)
        assertEquals(27, slashAll.targets.size)

        val slashNode = FleetControlPlane.parseIntent("/pqc aegis", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.PqcAudit
        assertTrue(!slashNode.allFleet)
        assertEquals(listOf("demo-bastion"), slashNode.targets.map { it.hostname })

        val naturalAll = FleetControlPlane.parseIntent("check pqc status across the fleet", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.PqcAudit
        assertTrue(naturalAll.allFleet)

        val naturalNode = FleetControlPlane.parseIntent("verify post-quantum kex on demo-guardian", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.PqcAudit
        assertTrue(!naturalNode.allFleet)
        assertEquals(listOf("demo-guardian"), naturalNode.targets.map { it.hostname })

        assertNull(FleetControlPlane.parseIntent("/pqc-audit", BuiltIns.CHARACTER_YUI))
    }

    @Test
    fun `sanitizeInstallPackages strips control-plane retry labels safely`() {
        assertEquals("htop", FleetControlPlane.sanitizeInstallPackages("htop"))
        assertEquals("htop btop", FleetControlPlane.sanitizeInstallPackages("control-plane: install htop btop (Void Linux / xbps)"))
        assertEquals("nvtop", FleetControlPlane.sanitizeInstallPackages("control-plane: install nvtop"))
    }

    @Test
    fun `parseIntent resolves slash deep inspection commands across all 8 categories`() {
        val sv = FleetControlPlane.parseIntent("/services ward", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.SERVICES, sv.category)
        assertEquals(listOf("demo-guardian"), sv.targets.map { it.hostname })

        val hw = FleetControlPlane.parseIntent("/gpu lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.HARDWARE, hw.category)
        assertEquals(listOf("demo-lab"), hw.targets.map { it.hostname })

        val ps = FleetControlPlane.parseIntent("/top prism", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.PROCESSES, ps.category)
        assertEquals(listOf("demo-pi5"), ps.targets.map { it.hostname })

        val dk = FleetControlPlane.parseIntent("/docker lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.CONTAINERS, dk.category)
        assertEquals(listOf("demo-lab"), dk.targets.map { it.hostname })

        val net = FleetControlPlane.parseIntent("/ports shiori", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.NETWORK, net.category)
        assertEquals(listOf("demo-exit-01"), net.targets.map { it.hostname })

        val logs = FleetControlPlane.parseIntent("/logs lab ollama", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.LOGS, logs.category)
        assertEquals(listOf("demo-lab"), logs.targets.map { it.hostname })
        assertEquals("ollama", logs.targetArg)

        val storage = FleetControlPlane.parseIntent("/storage aegis", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.STORAGE, storage.category)
        assertEquals(listOf("demo-bastion"), storage.targets.map { it.hostname })

        val triage = FleetControlPlane.parseIntent("/triage ward", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.TRIAGE, triage.category)
        assertEquals(listOf("demo-guardian"), triage.targets.map { it.hostname })
    }

    @Test
    fun `parseIntent resolves natural language deep inspections and fleet update sweep`() {
        val temps = FleetControlPlane.parseIntent("check gpu temps on demo-lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.HARDWARE, temps.category)
        assertEquals(listOf("demo-lab"), temps.targets.map { it.hostname })

        val procs = FleetControlPlane.parseIntent("what's eating cpu on prism", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.PROCESSES, procs.category)
        assertEquals(listOf("demo-pi5"), procs.targets.map { it.hostname })

        val docker = FleetControlPlane.parseIntent("check docker containers on lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.CONTAINERS, docker.category)

        val ports = FleetControlPlane.parseIntent("what ports are open on shiori", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.NETWORK, ports.category)

        val svcLogs = FleetControlPlane.parseIntent("show ollama logs on demo-lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.LOGS, svcLogs.category)
        assertEquals("ollama", svcLogs.targetArg)

        val triage = FleetControlPlane.parseIntent("why is demo-guardian lagging", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.TRIAGE, triage.category)

        val slashSweep = FleetControlPlane.parseIntent("/updates all", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.CheckUpdates
        assertTrue(slashSweep.allFleet)
        assertEquals(27, slashSweep.targets.size)

        val bareSlashSweep = FleetControlPlane.parseIntent("/updates", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.CheckUpdates
        assertTrue(bareSlashSweep.allFleet)

        val nlSweep = FleetControlPlane.parseIntent("which nodes need updates across the fleet", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.CheckUpdates
        assertTrue(nlSweep.allFleet)
    }

    @Test
    fun `FleetCommandGuard detects sudo requirement and supports multi-sudo chains`() {
        assertTrue(FleetCommandGuard.detectSudoRequired(0, "ok\nMIMI_SUDO_REQUIRED", "", "inspect_storage", ""))
        assertTrue(FleetCommandGuard.detectSudoRequired(1, "", "sudo: a password is required", "exec", "sudo sv status"))
        assertTrue(FleetCommandGuard.detectSudoRequired(1, "", "Sorry, try again.", "exec", "sudo dnf update"))
        assertTrue(FleetCommandGuard.detectSudoRequired(1, "", "doas: Authentication failed", "exec", "doas xbps-install -Su"))
        assertTrue(FleetCommandGuard.detectSudoRequired(1, "", "permission denied while trying to connect to the Docker daemon socket", "exec", "docker ps"))
        assertTrue(!FleetCommandGuard.detectSudoRequired(0, "all good", "", "exec", "df -h"))
        assertTrue(!FleetCommandGuard.detectSudoRequired(1, "", "No such file or directory", "exec", "cat /nope"))

        val (multi, pipeMulti) = FleetCommandGuard.prepareSudoCommand("sudo sv status /var/service/* && sudo xbps-install -Sun", hasPassword = true)
        assertTrue(pipeMulti)
        assertTrue(multi.contains("IFS= read -r _MPW"))
        assertTrue(multi.contains("printf '%s\\n' \"\$_MPW\" | sudo -S -p '' sv status"))
        assertTrue(multi.contains("printf '%s\\n' \"\$_MPW\" | sudo -S -p '' xbps-install"))

        val (chained, pipeChained) = FleetCommandGuard.prepareSudoCommand("echo check && sudo systemctl status sshd", hasPassword = true)
        assertTrue(pipeChained)
        assertEquals("echo check && sudo -S -p '' systemctl status sshd", chained)
    }

    @Test
    fun `FleetInspector sanitizes args builds scripts and summarizes output`() {
        assertEquals("ollama.service", FleetInspector.sanitizeTargetArg("ollama.service; rm -rf /"))
        assertEquals("sshd", FleetInspector.sanitizeTargetArg("  sshd`id`  "))

        val script = FleetInspector.buildScript(InspectCategory.LOGS, hasPassword = true, targetArg = "ollama")
        assertTrue(script.contains("IFS= read -r _MPW"))
        assertTrue(script.contains("ollama"))
        assertTrue(script.contains(FleetInspector.SUDO_SENTINEL))

        val summary = FleetInspector.summarize(
            category = InspectCategory.SERVICES,
            osName = "Void Linux",
            body = "INIT=runit\nrun: sshd: (pid 123) 500s\ndown: ollama: 2s\n",
            sudoRequired = false,
            targetArg = ""
        )
        assertTrue(summary.contains("Void Linux"))
        assertTrue(summary.contains("1 service(s) down"))

        val hwSummary = FleetInspector.summarize(
            category = InspectCategory.HARDWARE,
            osName = "Fedora",
            body = "Package id 0: +62.5°C\nGPU: 71.0°C",
            sudoRequired = true,
        )
        assertTrue(hwSummary.contains("71.0°C"))
        assertTrue(hwSummary.contains("Sudo needed"))
    }
}
