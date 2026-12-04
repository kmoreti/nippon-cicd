/*
 * NIPPON CI/CD — Jenkins first-boot bootstrap.
 *
 * Mounted to /usr/share/jenkins/ref/init.groovy.d/init.groovy and run on every
 * boot. It (1) creates the GitHub token credential the job needs to clone the
 * PRIVATE kmoreti/nippon repo, and (2) creates/updates the `nippon-cicd`
 * Pipeline job from the mounted config.xml. The jenkins/jenkins:lts-jdk21 image
 * already bundles git + workflow-cps + workflow-job, so no update-center install
 * is needed (and the LAN has no public update-center access).
 */
import jenkins.model.Jenkins
import com.cloudbees.plugins.credentials.SystemCredentialsProvider
import com.cloudbees.plugins.credentials.CredentialsScope
import com.cloudbees.plugins.credentials.domains.Domain
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl
import java.util.logging.Logger

log = Logger.getLogger('nippon-cicd-init')

// --- 1) GitHub token credential so the job can clone the PRIVATE nippon repo ---
// The job's SCM points at kmoreti/nippon.git (private), so a job-level checkout
// needs a token. It comes from the NIPPON_GH_TOKEN env var (the .env GITHUB_TOKEN
// injected by docker-compose). Created as a GLOBAL System credential.
try {
    def token = System.getenv('NIPPON_GH_TOKEN')
    if (token && token.trim()) {
        def store = SystemCredentialsProvider.getInstance().getStore()
        def domain = Domain.global()
        def id = 'nippon-gh-token'
        def existing = store.getCredentials(domain).find { it.id == id }
        def cred = new UsernamePasswordCredentialsImpl(
            CredentialsScope.GLOBAL, id,
            'NIPPON GitHub token (clone private kmoreti/nippon)',
            'x-access-token', token)
        if (existing != null) {
            store.updateCredentials(domain, existing, cred)
            log.info("updated credential ${id}")
        } else {
            store.addCredentials(domain, cred)
            log.info("created credential ${id}")
        }
    } else {
        log.warning('NIPPON_GH_TOKEN not set; skipping nippon-gh-token credential')
    }
} catch (Exception e) {
    log.warning("credential creation failed: ${e.message}")
}

// --- 1b) SonarQube login credential for the analysis ---
// This SonarQube 9.9.8 build accepts the default admin:admin login, but its
// user-token API 401s, so the analysis authenticates with admin:admin via a
// GLOBAL username/password credential the pipeline binds at run time.
try {
    def store = SystemCredentialsProvider.getInstance().getStore()
    def domain = Domain.global()
    def id = 'sonar-admin'
    def existing = store.getCredentials(domain).find { it.id == id }
    def cred = new UsernamePasswordCredentialsImpl(
        CredentialsScope.GLOBAL, id,
        'NIPPON SonarQube admin (analysis login)',
        'admin', 'admin')
    if (existing != null) {
        store.updateCredentials(domain, existing, cred)
        log.info("updated credential ${id}")
    } else {
        store.addCredentials(domain, cred)
        log.info("created credential ${id}")
    }
} catch (Exception e) {
    log.warning("sonar-admin credential creation failed: ${e.message}")
}

// --- 2) git safe.directory so checkout doesn't fail with "dubious
// ownership" (the pipeline build runs as root, but the workspace .git is
// owned by the jenkins user; trust all workspaces via the system config) ---
try {
    def proc = new ProcessBuilder('sh', '-c', 'git config --system --add safe.directory "*"')
        .redirectErrorStream(true).start()
    proc.waitFor()
    log.info("git safe.directory=* (avoids dubious-ownership on checkout)")
} catch (Exception e) {
    log.warning("git safe.directory setup failed: ${e.message}")
}


// --- 4) k3s deploy SSH key: materialise it inside the jenkins_home volume.
// Host bind mounts of ssh key paths do not materialise on Docker Desktop/WSL
// (they land as empty directories), and the pipeline reads K3S_SSH_KEY at the
// neutral path below. init.groovy writes it from NIPPON_DEPLOY_KEY_B64 (the
// base64 of the key that the k3s node's authorized_keys trusts) when absent.
try {
    def b64 = System.getenv('NIPPON_DEPLOY_KEY_B64')
    def keyFile = new File('/var/jenkins_home/k3s_deploy_key')
    if (b64 && b64.trim() && !keyFile.exists()) {
        keyFile.text = new String(b64.trim().decode('base64'))
        def chmod = new ProcessBuilder('chmod', '600', keyFile.absolutePath).start()
        chmod.waitFor()
        log.info("wrote k3s deploy key to ${keyFile}")
    } else if (!keyFile.exists()) {
        log.warning('no NIPPON_DEPLOY_KEY_B64 and no k3s deploy key on disk: the deploy stage will fail')
    }
} catch (Exception e) {
    log.warning("k3s deploy key setup failed: ${e.message}")
}

// --- 5) Pin GitHub domains in /etc/hosts (self-heal on every boot) ---
// On this network the DNS resolves github.com to an unreachable address
// (observed 4.208.26.x: TCP connect to :443 times out after ~21s), so the
// pipeline checkout dies with "Failed to connect to github.com port 443".
// The edge IP below is reachable from the container (verified via
// curl --resolve). Compose extra_hosts pins the same values at container
// creation; this guard re-applies them on EVERY Jenkins boot so the pin
// survives container recreation even when the container is created outside
// compose (idempotent: only appends what is missing).
try {
    def pins = ['140.82.114.3 github.com',
                '140.82.114.3 api.github.com',
                '140.82.114.3 codeload.github.com']
    def hosts = new File('/etc/hosts')
    // Normalize whitespace: compose extra_hosts writes tab-separated entries,
    // so a plain trim() comparison would miss them and double-pin on first boot.
    def existing = hosts.text.readLines().collect { it.replaceAll(/\s+/, ' ').trim() }
    def missing = pins.findAll { p -> existing.every { it != p && !it.startsWith(p) } }
    if (missing) {
        hosts.append(missing.join('\n') + '\n')
        log.info("pinned GitHub hosts in /etc/hosts: ${missing}")
    }
} catch (Exception e) {
    log.warning("/etc/hosts GitHub pin failed: ${e.message}")
}

// --- 3) pipeline jobs: create/update EVERY job mounted under /opt/nippon/jobs/
// Each job is a `config.xml` at /opt/nippon/jobs/<job-name>/config.xml. The
// controller mounts one config.xml per job, so we loop over all of them and
// create/update each. This keeps the full `nippon-cicd` CI/CD job AND the
// on-demand `nippon-postgres-deploy` job in sync with the repo on every boot
// without hard-coding a single job name.
try {
    def jobsDir = new File('/opt/nippon/jobs')
    if (!jobsDir.isDirectory()) {
        log.warning("no /opt/nippon/jobs directory; jobs will be created by scripts/seed.sh")
        return
    }
    def jenkins = Jenkins.get()
    def jobDirs = jobsDir.listFiles()?.findAll { it.isDirectory() }?.sort() ?: []
    if (jobDirs.isEmpty()) {
        log.warning("no job config.xml found under /opt/nippon/jobs; jobs will be created by scripts/seed.sh")
        return
    }
    jobDirs.each { dir ->
        def cfg = new File(dir, 'config.xml')
        if (!cfg.exists()) {
            log.warning("no config.xml in ${dir}; skipping")
            return
        }
        def name = dir.name
        try {
            if (jenkins.getItem(name) == null) {
                log.info("creating pipeline job ${name} from ${cfg}")
                jenkins.createProjectFromXML(name, new java.io.ByteArrayInputStream(cfg.text.getBytes('UTF-8')))
                log.info("job ${name} created")
            } else {
                // Job is already loaded from jenkins_home; a non-destructive
                // refresh is its own /job/<name>/config.xml endpoint (seed.sh),
                // so we leave it and its build history intact.
                log.info("job ${name} already loaded; refresh its definition via seed.sh if the config.xml changed")
            }
        } catch (Exception e) {
            log.warning("job ${name} creation/update failed: ${e.message} (seed.sh is the fallback)")
        }
    }
} catch (Exception e) {
    log.warning("init.groovy job creation failed: ${e.message} (seed.sh is the fallback)")
}
