// SPDX-License-Identifier: MPL-2.0
import Foundation
import UIKit
import Security

struct ProductFailure: LocalizedError { let message: String; var errorDescription: String? { message } }
enum ProductCore {
    static func call(root: URL, op: String, fields: [String:Any] = [:]) throws -> [String:Any] {
        var request = fields; request["schema"] = 1; request["root"] = root.path; request["op"] = op
        let input = String(data: try JSONSerialization.data(withJSONObject: request), encoding: .utf8)!
        guard let raw = input.withCString({ opensaab_product_json($0) }) else { throw ProductFailure(message: "Native product state unavailable") }
        defer { opensaab_free_string(raw) }
        guard let response = try JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String:Any], response["ok"] as? Bool == true else {
            let response = try? JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String:Any]
            throw ProductFailure(message: response?["error"] as? String ?? "Product operation failed safely")
        }
        return response["value"] as? [String:Any] ?? [:]
    }
    static func async(root: URL, op: String, fields: [String:Any] = [:]) async throws -> [String:Any] {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async { continuation.resume(with: Result { try call(root: root, op: op, fields: fields) }) }
        }
    }
}
struct CatalogImage: Identifiable {
    let id, label, language, url: String
    let runnable: Bool
    init?(_ row: [String:Any]) {
        guard let id=row["id"] as? String, let label=row["label"] as? String else { return nil }
        self.id=id; self.label=label; language=row["language"] as? String ?? "unknown"
        url=row["url"] as? String ?? ""; runnable=row["runnable"] as? Bool ?? true
    }
}

// Bounded ephemeral HTTPS, strict redirect refusal. No cookies, identifiers or implicit retries.
final class BoundedHTTPS: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock=NSLock()
    private var bytes=Data(), response: HTTPURLResponse?, limit=0
    private var completion: ((Result<(Data,Int),Error>)->Void)?
    private var session: URLSession?, task: URLSessionDataTask?
    func run(_ request: URLRequest, limit: Int, configuration: URLSessionConfiguration? = nil, resourceTimeout: TimeInterval = 45, requestTimeout: TimeInterval = 15, completion: @escaping (Result<(Data,Int),Error>)->Void) {
        guard request.url?.scheme == "https", limit > 0 else {completion(.failure(ProductFailure(message:"HTTPS is required")));return}
        self.limit=limit; self.completion=completion
        let config=configuration ?? URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest=requestTimeout; config.timeoutIntervalForResource=resourceTimeout
        config.httpCookieStorage=nil; config.urlCredentialStorage=nil; config.urlCache=nil
        session=URLSession(configuration: config, delegate: self, delegateQueue: nil)
        task=session?.dataTask(with: request); task?.resume()
    }
    func cancel() { task?.cancel() }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest, completionHandler: @escaping (URLRequest?)->Void) { completionHandler(nil) }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition)->Void) {
        guard let http=response as? HTTPURLResponse, http.url?.scheme=="https", response.expectedContentLength <= Int64(limit) else { completionHandler(.cancel); return }
        self.response=http; completionHandler(.allow)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if bytes.count+data.count>limit { dataTask.cancel(); return }; bytes.append(data)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock(); let callback=completion; completion=nil; lock.unlock()
        defer { session.finishTasksAndInvalidate(); self.task=nil; self.session=nil }
        if let error { callback?(.failure(error)) }
        else if let response { callback?(.success((bytes,response.statusCode))) }
        else { callback?(.failure(ProductFailure(message: "No HTTPS response"))) }
    }
}

@MainActor
final class ProductModel: ObservableObject {
    let root: URL
    @Published var catalog: [CatalogImage] = []
    @Published var library: [CatalogImage] = []
    @Published var languages: [(String,String)] = []
    @Published var selectedLanguage = UserDefaults.standard.string(forKey: "diagnosticLanguage") ?? "en"
    @Published var selection = "tech2win_card_saab_nao_v9.250_en"
    @Published var activeLabel = "Existing card (preserved)"
    @Published var activeLanguage = "unknown"
    @Published var securityLabel = "[N/A]"
    @Published var freshness = "Age unknown"
    @Published var securityDetails = "No readable security data yet."
    @Published var busy = false
    @Published var message = ""
    @Published var error: String?
    @Published var reports: [String] = []
    @Published var reportTitles: [String:String] = [:]
    @Published var reportText = ""
    @Published var reportSelection = ""
    @Published var supportDescription = ""
    @Published var testingContext = "Without an adapter"
    @Published var contact = ""
    @Published var contactConsent = false
    @Published var reviewedReport = ""
    @Published var savedReportID = ""
    @Published var receipt = ""
    @Published var supportMessage = ""
    @Published var uploadConsent = false
    @Published var healthReason: String?
    @Published var updateOffer: [String:Any]?
    @Published var updateMessage = ""
    @Published var automaticUpdates = UserDefaults.standard.object(forKey:"automaticUpdates") as? Bool ?? true
    @Published var passwordMessage = ""
    private var request: BoundedHTTPS?, updateRequest: BoundedHTTPS?, cancelFile: URL?
    private var checkingUpdates = false
    private var foreground=true, sessionRunning=false, seenHeartbeat=false, alerted=false
    private var heartbeat=ProcessInfo.processInfo.systemUptime, lastUI=ProcessInfo.processInfo.systemUptime
    private var inputAt: Double?, healthTimer: Timer?
    private let stateMarker: URL
    static var reportUploadEnabled: Bool {Bundle.main.object(forInfoDictionaryKey:"OpenSAABSupportUploadEnabled") as? Bool ?? false}
    var canSendReviewedReport: Bool { Self.reportUploadEnabled && !busy && uploadConsent && !reviewedReport.isEmpty && receipt.isEmpty }
    static var version: String { Bundle.main.infoDictionary?["OpenSAABFullVersion"] as? String ?? "unknown" }
    static var build: Int { Int(Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "0") ?? 0 }
    static var deviceModel: String {
        if let sim=ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"] { return sim }
        var uts=utsname(); uname(&uts)
        let capacity = MemoryLayout.size(ofValue: uts.machine)
        return withUnsafePointer(to: &uts.machine) { $0.withMemoryRebound(to: CChar.self, capacity: capacity) { String(cString:$0) } }
    }
    var choices: [CatalogImage] { catalog.filter { $0.language==selectedLanguage } }
    init(root: URL) {
        self.root=root; stateMarker=root.appendingPathComponent("session-active.json")
        if FileManager.default.fileExists(atPath: stateMarker.path) {
            healthReason="session_interrupted"
            _ = try? ProductCore.call(root: root,op:"record_event",fields:["kind":"session_interrupted"])
            try? FileManager.default.removeItem(at: stateMarker)
        }
        healthTimer=Timer.scheduledTimer(withTimeInterval:1,repeats:true) { [weak self] _ in Task { @MainActor in self?.healthTick() } }
        Task { await refresh()
            if let saved=try? await ProductCore.async(root:root,op:"support_resume") { restoreSupportReport(saved) }
        }
    }
    func restoreSupportReport(_ saved: [String:Any]) {
        reviewedReport=saved["text"] as? String ?? "";savedReportID=saved["id"] as? String ?? ""
        receipt=saved["stored"] as? Bool == true ? saved["report_id"] as? String ?? "" : ""
        uploadConsent=false
        if !reviewedReport.isEmpty {
            supportMessage=receipt.isEmpty ? "Saved report restored locally. Review and confirm before uploading." : "Already sent. Receipt: " + receipt
        }
    }
    func refresh() async {
        do {
            let state=try await ProductCore.async(root:root,op:"state")
            let firmware=state["firmware"] as? [String:Any] ?? [:]
            let cat=firmware["catalog"] as? [String:Any] ?? [:]
            catalog=(cat["entries"] as? [[String:Any]] ?? []).compactMap(CatalogImage.init)
            library=(firmware["library"] as? [[String:Any]] ?? []).compactMap(CatalogImage.init)
            languages=(cat["languages"] as? [[String:String]] ?? []).compactMap { row in guard let code=row["code"],let name=row["name"] else{return nil};return (code,name) }
            let active=firmware["active"] as? [String:Any] ?? [:]; activeLabel=active["label"] as? String ?? "Existing card (preserved)"; activeLanguage=active["language"] as? String ?? "unknown"
            showSecurity(state["security"] as? [String:Any] ?? [:]); selectLanguage(selectedLanguage)
        } catch { self.error=error.localizedDescription }
    }
    private func showSecurity(_ st: [String:Any]) {
        securityLabel=st["auth_status"] as? String ?? "[N/A]"; freshness=st["freshness"] as? String ?? "Age unknown"
        securityDetails=(st["description"] as? String ?? "")+"\n\n"+(st["status_utc"] as? String ?? "No matching import timestamp")+"\n\n"+(st["details"] as? String ?? "")+"\n\n"+(st["processing_limit"] as? String ?? "")
    }
    func selectLanguage(_ value: String) {
        selectedLanguage=value; UserDefaults.standard.set(value,forKey:"diagnosticLanguage")
        if !choices.contains(where:{$0.id==selection}),let first=choices.first(where:{$0.runnable}) {selection=first.id}
    }
    func cancel() { request?.cancel();updateRequest?.cancel(); if let cancelFile {try? Data().write(to:cancelFile)} }
    func install(_ input: URL, component: String, selection: String? = nil) async throws {
        guard !busy else{throw ProductFailure(message:"Another setup operation is running")};busy=true
        let marker=root.appendingPathComponent(".cancel-"+UUID().uuidString);cancelFile=marker
        defer {busy=false;cancelFile=nil;try? FileManager.default.removeItem(at:marker)}
        var fields:[String:Any]=["input":input.path,"component":component,"cancel":marker.path]
        if let selection {fields["selection"]=selection}
        let result=try await ProductCore.async(root:root,op:"install",fields:fields)
        message=result["message"] as? String ?? "Files installed";await refresh()
    }
    func activate(_ image: CatalogImage) async {
        guard !busy else{return};busy=true;defer{busy=false}
        do{let result=try await ProductCore.async(root:root,op:"activate",fields:["id":image.id]);message=result["message"] as? String ?? "Software selected";await refresh()}catch{self.error=error.localizedDescription}
    }
    func download() async -> Bool {
        guard !busy else { return false }
        guard let image=catalog.first(where:{$0.id==selection}),let url=URL(string:image.url),url.scheme=="https" else {
            error="Choose an available diagnostic language and software version."
            return false
        }
        error=nil;busy=true;message="Downloading selected diagnostic software…"
        let temp=root.appendingPathComponent(".download-"+UUID().uuidString)
        let marker=root.appendingPathComponent(".cancel-"+UUID().uuidString);cancelFile=marker
        defer{busy=false;request=nil;cancelFile=nil;try? FileManager.default.removeItem(at:temp);try? FileManager.default.removeItem(at:marker)}
        do{let (data,status)=try await fetch(URLRequest(url:url),limit:40*1024*1024)
            guard status==200 else{throw ProductFailure(message:"Download unavailable (HTTP \(status)); current software preserved")}
            try data.write(to:temp,options:.atomic)
            let result=try await ProductCore.async(root:root,op:"install",fields:["input":temp.path,"component":"card.bin","selection":image.id,"cancel":marker.path])
            message=result["message"] as? String ?? "Downloaded and verified";await refresh()
            return true
        }catch{self.error=error.localizedDescription;return false}
    }
    func resetSecurity() async {
        guard !busy else{return};busy=true;defer{busy=false}
        do{let result=try await ProductCore.async(root:root,op:"security_reset");message=result["message"] as? String ?? "Security data cleared";await refresh()}catch{self.error=error.localizedDescription}
    }
    func listReports() async {
        do{let v=try await ProductCore.async(root:root,op:"reports",fields:["action":"list"]);let rows=v["reports"] as? [[String:String]] ?? [];reports=rows.compactMap{$0["id"]};reportTitles=Dictionary(rows.compactMap { row in row["id"].map { ($0,row["title"] ?? $0) } }, uniquingKeysWith: { first,_ in first })}catch{self.error=error.localizedDescription}
    }
    func readReport(_ id:String) async {
        do{let v=try await ProductCore.async(root:root,op:"reports",fields:["action":"read","id":id]);reportText=v["text"] as? String ?? "";reportSelection=id}catch{self.error=error.localizedDescription}
    }
    func beginIncidentReport() {
        reviewedReport="";savedReportID="";receipt="";uploadConsent=false
        supportDescription="";contactConsent=false
        supportMessage="Describe this incident and prepare an updated report. Nothing has been uploaded."
    }
    func prepareReport() async {
        guard !busy else{return};busy=true;defer{busy=false}
        do{var description="Testing context: \(testingContext)\n"+supportDescription
            if contactConsent && !contact.isEmpty {description+="\nOptional follow-up contact (explicitly approved): "+contact}
            let host:[String:Any]=["platform":"ios","arch":"arm64","version":Self.version,"build":String(Self.build),"os_version":UIDevice.current.systemVersion,"model":Self.deviceModel,"ram_total_bytes":ProcessInfo.processInfo.physicalMemory,"runtime_cpu_count":ProcessInfo.processInfo.processorCount,"display_width_px":Int(UIScreen.main.bounds.width*UIScreen.main.scale),"display_height_px":Int(UIScreen.main.bounds.height*UIScreen.main.scale)]
            let v=try await ProductCore.async(root:root,op:"support",fields:["action":"support_collect","description":description,"host":host])
            reviewedReport=v["text"] as? String ?? "";savedReportID=v["id"] as? String ?? "";receipt="";uploadConsent=false;supportMessage="Prepared locally. Review before sending; nothing uploaded."
        }catch{self.error=error.localizedDescription}
    }
    func uploadReport() async {
        guard canSendReviewedReport else{return};busy=true;defer{busy=false;request=nil}
        do{
            var req=URLRequest(url:URL(string:"https://www.opensaab.com/api/support/reports")!);req.httpMethod="POST"
            req.setValue("application/json",forHTTPHeaderField:"Content-Type");req.setValue("support-report-v1",forHTTPHeaderField:"X-OpenSAAB-Consent")
            req.httpBody=Data(reviewedReport.utf8)
            guard req.httpBody!.count<=65536 else{throw ProductFailure(message:"Report exceeds upload limit")}
            let (data,status)=try await fetch(req,limit:4096)
            let value=try await ProductCore.async(root:root,op:"support",fields:["action":"support_receipt","saved_id":savedReportID,"reviewed_text":reviewedReport,"status":status,"body":String(data:data,encoding:.utf8) ?? "","network":""])
            if value["stored"] as? Bool==true {receipt=value["report_id"] as? String ?? "";uploadConsent=false;supportMessage="Stored privately by OpenSAAB. Receipt: "+receipt
                if value["delivery_recorded"] as? Bool == false {supportMessage += ". Local delivery record could not be saved; keep this receipt before closing the app."}
            }
            else{supportMessage=value["message"] as? String ?? "Storage not confirmed. Local report retained."}
        }catch{supportMessage="Could not confirm upload. Your reviewed report is kept; retry when ready."}
    }
    private func fetch(_ request:URLRequest,limit:Int,update:Bool=false) async throws -> (Data,Int) {
        try await withCheckedThrowingContinuation{continuation in let client=BoundedHTTPS();if update{self.updateRequest=client}else{self.request=client};client.run(request,limit:limit){continuation.resume(with:$0)}}
    }
    func checkUpdates(manual:Bool=true) async {
        guard !sessionRunning,!busy,!checkingUpdates,foreground else{return}
        checkingUpdates=true;defer{checkingUpdates=false;updateRequest=nil}
        let now=Date(),prefs=UserDefaults.standard
        func policy() -> [String:Any] {
            func ms(_ key:String)->Any {guard let date=prefs.object(forKey:key) as? Date else{return NSNull()};return max(0,Int(date.timeIntervalSince1970*1000))}
            return (try? ProductCore.call(root:root,op:"update_policy",fields:["now_ms":Int(Date().timeIntervalSince1970*1000),"manual":manual,"automatic":automaticUpdates,"foreground":foreground,"running":sessionRunning,"busy":busy,"last_attempt_ms":ms("updateAttempt"),"cache_ms":ms("updateCatalogDate"),"snooze_ms":ms("updateSnooze")])) ?? [:]
        }
        guard policy()["should_check"] as? Bool == true else{return}
        prefs.set(now,forKey:"updateAttempt")
        do{let (data,status)=try await fetch(URLRequest(url:URL(string:"https://www.opensaab.com/static/t2/releases.json")!),limit:65536,update:true)
            guard status==200,let cat=try JSONSerialization.jsonObject(with:data) as? [String:Any] else{throw ProductFailure(message:"Release catalog unavailable")}
            let value=try await ProductCore.async(root:root,op:"update_selection",fields:["catalog":cat,"installed_build":Self.build])
            guard foreground,!sessionRunning else{return}
            guard policy()["allow_offer"] as? Bool == true else{return}
            updateMessage=value["message"] as? String ?? "New iOS release available"
            if value["available"] as? Bool==true {prefs.set(data,forKey:"updateCatalog");prefs.set(now,forKey:"updateCatalogDate");updateOffer=value}else{updateOffer=nil;prefs.removeObject(forKey:"updateCatalog")}
        }catch{
            if manual{updateMessage="Couldn’t check for updates. Offline use and your files are unchanged."}
            if let saved=prefs.data(forKey:"updateCatalog"),let date=prefs.object(forKey:"updateCatalogDate") as? Date,policy()["use_cache"] as? Bool == true {
                if let cat=(try? JSONSerialization.jsonObject(with:saved)) as? [String:Any],let offer=try? await ProductCore.async(root:root,op:"update_selection",fields:["catalog":cat,"installed_build":Self.build]),offer["available"] as? Bool == true {updateOffer=offer;updateMessage="Saved update notice; last checked " + date.formatted()}
            }
        }
    }
    func remindTomorrow(){UserDefaults.standard.set(Date().addingTimeInterval(86400),forKey:"updateSnooze");updateOffer=nil}
    func sceneActive(_ active:Bool) {foreground=active;lastUI=ProcessInfo.processInfo.systemUptime;inputAt=nil
        if !active{updateOffer=nil;cancel()}
        if sessionRunning{event(active ? "foreground":"background")}
        if active{heartbeat=ProcessInfo.processInfo.systemUptime;Task{await checkUpdates(manual:false)}}
    }
    func sessionBegan(run:URL){updateRequest?.cancel();sessionRunning=true;heartbeat=ProcessInfo.processInfo.systemUptime;lastUI=heartbeat;seenHeartbeat=false;alerted=false;inputAt=nil;updateOffer=nil
        try? JSONSerialization.data(withJSONObject:["run":run.lastPathComponent,"utc":ISO8601DateFormatter().string(from:Date())]).write(to:stateMarker,options:.atomic)
    }
    func receivedFrame(changed:Bool){heartbeat=ProcessInfo.processInfo.systemUptime;seenHeartbeat=true;if changed{inputAt=nil}}
    func input(){if inputAt==nil{inputAt=ProcessInfo.processInfo.systemUptime}}
    func sessionEnded(expected:Bool){sessionRunning=false;inputAt=nil;try? FileManager.default.removeItem(at:stateMarker);if !expected{healthReason="unexpected_emulator_exit"};event(expected ? "normal_stop":"unexpected_emulator_exit");Task{await refresh()}}
    private func event(_ kind:String){let root=self.root;Task{_ = try? await ProductCore.async(root:root,op:"record_event",fields:["kind":kind])}}
    private func healthTick(){let now=ProcessInfo.processInfo.systemUptime
        let fields:[String:Any]=["now_ms":Int(now*1000),"ui_ms":Int(lastUI*1000),"heartbeat_ms":Int(heartbeat*1000),"seen_heartbeat":seenHeartbeat,"foreground":foreground,"running":sessionRunning,"alerted":alerted,"input_ms":inputAt.map{Int($0*1000)} as Any? ?? NSNull()]
        if let value=try? ProductCore.call(root:root,op:"health_reason",fields:fields),let reason=value["reason"] as? String{alerted=true;healthReason=reason;event(reason)}
        lastUI=now
    }
    func savePassword(_ value:String) {let account="security-service-password",service="com.opensaab.t2.ios.preview"
        let query:[String:Any]=[kSecClass as String:kSecClassGenericPassword,kSecAttrService as String:service,kSecAttrAccount as String:account]
        SecItemDelete(query as CFDictionary)
        if value.isEmpty{passwordMessage="Saved password removed.";return}
        var item=query;item[kSecValueData as String]=Data(value.utf8);item[kSecAttrAccessible as String]=kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        passwordMessage=SecItemAdd(item as CFDictionary,nil)==errSecSuccess ? "Password stored in this device’s Keychain. It has not been sent to a service." : "Could not store the password."
    }
}
