// SPDX-License-Identifier: MPL-2.0
import Foundation
import IOKit
import IOKit.serial
import Darwin

// A serial-service termination is OS evidence, not proof of a physical unplug.
// The owning thread retains this context through run-loop/notification teardown.
final class USBTerminationObserver {
  private let path:String, directory:URL
  private let lock=NSLock()
  private var loop:CFRunLoop?, thread:Thread?, closed=false, armed=false
  init(path:String,directory:URL) {
    self.path=path;self.directory=directory
    let worker=Thread { [self] in self.listen() };thread=worker
    worker.name="OpenSAAB Nano USB termination evidence";worker.start()
  }
  private func listen() {
    let current=CFRunLoopGetCurrent()!
    lock.lock();if closed {thread=nil;lock.unlock();return};loop=current;lock.unlock()
    defer {lock.lock();loop=nil;thread=nil;lock.unlock()}
    guard let port=IONotificationPortCreate(kIOMainPortDefault),let match=IOServiceMatching(kIOSerialBSDServiceValue) else{return}
    defer {IONotificationPortDestroy(port)}
    let matching=match as NSMutableDictionary
    matching[kIOPropertyMatchKey]=[kIOCalloutDeviceKey:path]
    var iterator:io_iterator_t=0
    let callback:IOServiceMatchingCallback={context,iterator in
      guard let context else{return}
      Unmanaged<USBTerminationObserver>.fromOpaque(context).takeUnretainedValue().drain(iterator)
    }
    guard IOServiceAddMatchingNotification(port,kIOTerminatedNotification,matching,callback,Unmanaged.passUnretained(self).toOpaque(),&iterator)==KERN_SUCCESS else{return}
    defer {IOObjectRelease(iterator)}
    guard let source=IONotificationPortGetRunLoopSource(port)?.takeUnretainedValue() else{return}
    CFRunLoopAddSource(current,source,.defaultMode)
    defer {CFRunLoopRemoveSource(current,source,.defaultMode)}
    drain(iterator) // Empty initial matches to arm; do not report historical removal.
    lock.lock();armed=true;let stop=closed;lock.unlock()
    if !stop {
      while true {
        lock.lock();let done=closed;lock.unlock();if done {break}
        CFRunLoopRunInMode(.defaultMode,0.25,true)
      }
    }
  }
  private func drain(_ iterator:io_iterator_t) {
    while true {
      let entry=IOIteratorNext(iterator);if entry==0 {break};IOObjectRelease(entry)
      lock.lock();let record=armed && !closed;lock.unlock()
      if record {
        var stamp=timespec();guard clock_gettime(CLOCK_MONOTONIC_RAW,&stamp)==0 else{continue}
        let event:[String:Any]=["schema":1,"event":"usb_serial_service_terminated","clock":"monotonic_raw_ms",
          "usb_detached_monotonic_ms":UInt64(stamp.tv_sec)*1000+UInt64(stamp.tv_nsec)/1_000_000,
          "observed_utc":ISO8601DateFormatter().string(from:Date()),"physical_unplug_verified":false]
        try? JSONSerialization.data(withJSONObject:event).write(to:directory.appendingPathComponent("usb-termination.json"),options:.atomic)
      }
    }
  }
  var stopped:Bool {lock.lock();defer{lock.unlock()};return thread == nil}
  func close() {lock.lock();closed=true;let current=loop;lock.unlock();if let current {CFRunLoopStop(current)}}
  deinit {close()}
}
